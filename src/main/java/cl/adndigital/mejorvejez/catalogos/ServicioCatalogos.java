package cl.adndigital.mejorvejez.catalogos;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import cl.adndigital.mejorvejez.comun.CargaUnica;
import cl.adndigital.mejorvejez.comun.ExcepcionReglaNegocio;

/**
 * Resuelve y valida IDs de catálogo (estados y opciones de negocio) para el
 * resto de los servicios de la aplicación. Los catálogos los siembra
 * {@code V2__catalogos.sql} y no cambian en caliente (cualquier cambio llega
 * por una migración de Flyway, es decir, con un despliegue que reinicia la
 * aplicación), así que se cachean en memoria:
 * <ul>
 * <li>estados: carga perezosa por dominio ({@code NOMBRE_TABLA.NOMBRE_CAMPO});
 * la primera consulta de cada dominio trae el catálogo completo (activos e
 * inactivos) y las siguientes solo leen el mapa. La usan {@link #idEstado},
 * {@link #validarEstado} y {@link #estadoActivo};</li>
 * <li>opciones de negocio: todo {@code CATALOGO_NEGOCIO} (activas e
 * inactivas) en la primera validación; la usan {@link #validarOpcion} y
 * {@link #opcionValida}.</li>
 * </ul>
 * Motivo (rendimiento, 2026-12): en producción cada viaje a Oracle cuesta
 * ~230 ms, y cada validación de catálogo era un {@code findById}. {@link
 * #listarEstados}, {@link #listarOpciones} y {@link
 * #descripcionesDeOpciones} siguen leyendo la base (los usan las pantallas de
 * catálogo y cachés propias de otros componentes).
 *
 * <p>La caché de estados usa {@link ConcurrentHashMap#computeIfAbsent}, que
 * es atómico por clave, así que varios hilos resolviendo el mismo dominio (o
 * dominios distintos) en paralelo no corrompen el mapa ni cargan el mismo
 * dominio dos veces. La de opciones es una carga idempotente e inmutable
 * publicada con {@link CargaUnica} (si dos hilos la cargan a la vez, ambos
 * terminan usando la misma instancia).
 */
@Service
public class ServicioCatalogos {

    private final RepositorioCatalogoEstado repositorioEstado;
    private final RepositorioOpcionCatalogo repositorioOpcion;
    private final Map<String, DominioEstados> cacheEstados = new ConcurrentHashMap<>();
    private final CargaUnica<Map<Long, OpcionEnCache>> cacheOpciones = new CargaUnica<>(this::cargarOpciones);

    /** Un estado del catálogo tal como quedó en la caché. */
    private record EstadoEnCache(long idEstado, String codigo, String descripcion, Integer orden, boolean activo) {
    }

    /** Todos los estados (activos e inactivos) de un dominio, por código y por id. */
    private record DominioEstados(Map<String, Long> idPorCodigo, Map<Long, EstadoEnCache> porId) {
    }

    /** Una opción de negocio tal como quedó en la caché. */
    private record OpcionEnCache(long idOpcion, TipoCatalogo tipo, String codigo, String descripcion,
            Integer orden) {
    }

    public ServicioCatalogos(RepositorioCatalogoEstado repositorioEstado,
                             RepositorioOpcionCatalogo repositorioOpcion) {
        this.repositorioEstado = repositorioEstado;
        this.repositorioOpcion = repositorioOpcion;
    }

    /**
     * Resuelve el ID del estado {@code codigo} dentro del dominio {@code
     * tabla.campo}. Un código que no existe en el catálogo es un error de
     * programación (código hardcodeado mal escrito, o catálogo no
     * sembrado), no una regla de negocio de la petición: por eso lanza
     * {@link IllegalStateException} en vez de una excepción de negocio.
     */
    public long idEstado(String tabla, String campo, String codigo) {
        Long idEstado = dominio(tabla, campo).idPorCodigo().get(codigo);
        if (idEstado == null) {
            throw new IllegalStateException(
                    "No existe el estado '" + codigo + "' en el catálogo " + tabla + "." + campo);
        }
        return idEstado;
    }

    /**
     * Verifica que {@code idEstado} pertenezca al dominio {@code
     * tabla.campo}. Un ID de otro dominio (o inexistente) es un dato
     * inválido de la petición, no un error de programación: por eso lanza
     * {@link ExcepcionReglaNegocio}.
     */
    public void validarEstado(long idEstado, String tabla, String campo) {
        if (!dominio(tabla, campo).porId().containsKey(idEstado)) {
            throw new ExcepcionReglaNegocio("El estado indicado no corresponde a " + tabla + "." + campo);
        }
    }

    /**
     * El estado {@code idEstado} si pertenece al dominio {@code tabla.campo}
     * y está activo; vacío si es de otro dominio, no existe o está
     * desactivado. Equivale a buscarlo en {@link #listarEstados}, pero desde
     * la caché (sin consultar la base).
     */
    public Optional<RespuestaEstado> estadoActivo(String tabla, String campo, long idEstado) {
        return Optional.ofNullable(dominio(tabla, campo).porId().get(idEstado))
                .filter(EstadoEnCache::activo)
                .map(estado -> new RespuestaEstado(estado.idEstado(), estado.codigo(), estado.descripcion(),
                        estado.orden()));
    }

    /** Verifica que {@code idOpcion} pertenezca al catálogo {@code tipo}. */
    public void validarOpcion(long idOpcion, TipoCatalogo tipo) {
        opcionValida(idOpcion, tipo, "La opción indicada no pertenece al catálogo " + tipo);
    }

    /**
     * Igual que {@link #validarOpcion}, pero devuelve la opción (para guardar
     * su descripción) y usa {@code mensajeSiInvalida} como texto del error,
     * para que el usuario no vea el nombre interno del catálogo.
     *
     * @throws ExcepcionReglaNegocio {@code idOpcion} no existe o es de otro tipo.
     */
    public RespuestaOpcion opcionValida(long idOpcion, TipoCatalogo tipo, String mensajeSiInvalida) {
        return Optional.ofNullable(opciones().get(idOpcion))
                .filter(opcion -> opcion.tipo() == tipo)
                .map(opcion -> new RespuestaOpcion(opcion.idOpcion(), opcion.codigo(), opcion.descripcion(),
                        opcion.orden()))
                .orElseThrow(() -> new ExcepcionReglaNegocio(mensajeSiInvalida));
    }

    /** Estados activos del dominio {@code tabla.campo}, en orden de presentación. */
    public List<RespuestaEstado> listarEstados(String tabla, String campo) {
        return repositorioEstado.findByNombreTablaAndNombreCampoAndActivoTrueOrderByOrdenAsc(tabla, campo)
                .stream()
                .map(estado -> new RespuestaEstado(estado.getIdEstado(), estado.getCodigoEstado(),
                        estado.getDescripcion(), estado.getOrden()))
                .toList();
    }

    /** Opciones activas del catálogo {@code tipo}, en orden de presentación. */
    public List<RespuestaOpcion> listarOpciones(TipoCatalogo tipo) {
        return repositorioOpcion.findByTipoCatalogoAndActivoTrueOrderByOrdenAsc(tipo)
                .stream()
                .map(opcion -> new RespuestaOpcion(opcion.getIdOpcion(), opcion.getCodigo(),
                        opcion.getDescripcion(), opcion.getOrden()))
                .toList();
    }

    /**
     * Descripción de cada opción del catálogo {@code tipo} (activas e
     * inactivas, para resolver también datos guardados con una opción ya
     * retirada), por {@code idOpcion}. Una sola consulta: sirve para
     * resolver varias filas sin una consulta por fila.
     */
    public Map<Long, String> descripcionesDeOpciones(TipoCatalogo tipo) {
        return repositorioOpcion.findByTipoCatalogo(tipo).stream()
                .collect(Collectors.toMap(OpcionCatalogo::getIdOpcion, OpcionCatalogo::getDescripcion));
    }

    private DominioEstados dominio(String tabla, String campo) {
        return cacheEstados.computeIfAbsent(claveDominio(tabla, campo), clave -> cargarDominio(tabla, campo));
    }

    private DominioEstados cargarDominio(String tabla, String campo) {
        List<EstadoEnCache> estados = repositorioEstado.findByNombreTablaAndNombreCampo(tabla, campo).stream()
                .map(estado -> new EstadoEnCache(estado.getIdEstado(), estado.getCodigoEstado(),
                        estado.getDescripcion(), estado.getOrden(), Boolean.TRUE.equals(estado.getActivo())))
                .toList();
        return new DominioEstados(
                estados.stream().collect(Collectors.toUnmodifiableMap(EstadoEnCache::codigo, EstadoEnCache::idEstado)),
                estados.stream().collect(Collectors.toUnmodifiableMap(EstadoEnCache::idEstado, Function.identity())));
    }

    private Map<Long, OpcionEnCache> opciones() {
        return cacheOpciones.obtener();
    }

    private Map<Long, OpcionEnCache> cargarOpciones() {
        return repositorioOpcion.findAll().stream()
                .map(opcion -> new OpcionEnCache(opcion.getIdOpcion(), opcion.getTipoCatalogo(),
                        opcion.getCodigo(), opcion.getDescripcion(), opcion.getOrden()))
                .collect(Collectors.toUnmodifiableMap(OpcionEnCache::idOpcion, Function.identity()));
    }

    private String claveDominio(String tabla, String campo) {
        return tabla + "." + campo;
    }
}
