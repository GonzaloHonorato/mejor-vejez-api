package cl.adndigital.mejorvejez.auditoria;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import cl.adndigital.mejorvejez.catalogos.ServicioCatalogos;
import cl.adndigital.mejorvejez.comun.FiltroCorrelacion;

import tools.jackson.databind.json.JsonMapper;

/**
 * Registra eventos de auditoría (HU-12) en {@code EVENTO_AUDITORIA}, append-only
 * (el trigger {@code TRG_AUDITORIA_INMUTABLE} impide modificarlos o
 * eliminarlos). El ID de correlación no lo recibe el llamador: lo toma del
 * MDC (clave {@link FiltroCorrelacion#CLAVE_MDC_ID_CORRELACION}), donde lo
 * deja {@code FiltroCorrelacion} por cada petición. Los detalles se filtran
 * con {@link FiltroDatosSensibles} antes de serializarse (regla 12 de la
 * Fase 7); el mismo filtro se vuelve a aplicar en la lectura (defensa en
 * profundidad).
 */
@Service
public class ServicioAuditoria {

    /** Texto de detalles hasta el que el lote JDBC enlaza el CLOB como {@code String} sin riesgo. */
    private static final int MAXIMO_CARACTERES_DETALLES_EN_LOTE = 4000;
    private static final String INSERTAR_EN_LOTE = "INSERT INTO EVENTO_AUDITORIA (NOMBRE_SERVICIO, TIPO_ENTIDAD, "
            + "ID_ENTIDAD, ID_GRUPO, ID_USUARIO_ACTOR, CODIGO_ACCION, FECHA_EVENTO, ID_RESULTADO, ID_CORRELACION, "
            + "DETALLES_JSON) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final RepositorioEventoAuditoria repositorio;
    private final JdbcTemplate jdbc;
    private final ServicioCatalogos servicioCatalogos;
    private final Clock reloj;
    private final JsonMapper jsonMapper;

    public ServicioAuditoria(RepositorioEventoAuditoria repositorio, ServicioCatalogos servicioCatalogos,
            Clock reloj, JsonMapper jsonMapper, JdbcTemplate jdbc) {
        this.repositorio = repositorio;
        this.jdbc = jdbc;
        this.servicioCatalogos = servicioCatalogos;
        this.reloj = reloj;
        this.jsonMapper = jsonMapper;
    }

    /** Registra el evento participando en la transacción del llamador. */
    @Transactional
    public void registrar(EventoARegistrar evento) {
        persistir(evento);
    }

    /**
     * Registra el evento en una transacción propia ({@code REQUIRES_NEW}),
     * que confirma aunque la transacción del llamador haga rollback. Úsalo
     * para fallos y rechazos que deben quedar registrados igual.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void registrarEnTransaccionPropia(EventoARegistrar evento) {
        persistir(evento);
    }

    /**
     * Registra varios eventos participando en la transacción del llamador,
     * en un solo lote JDBC (un viaje a la base) en vez de un {@code INSERT}
     * por evento: Hibernate no agrupa los {@code INSERT} de entidades con id
     * {@code IDENTITY}, y en producción cada viaje cuesta ~230 ms (el
     * recálculo de un cambio de horario audita una cancelación por tarea).
     * Mismas columnas, filtro de datos sensibles, correlación y fecha que
     * {@link #registrar}. Un evento con detalles de más de {@value
     * #MAXIMO_CARACTERES_DETALLES_EN_LOTE} caracteres se registra aparte, por
     * Hibernate (el lote enlaza el CLOB como texto).
     */
    @Transactional
    public void registrarEnLote(List<EventoARegistrar> eventos) {
        if (eventos.isEmpty()) {
            return;
        }
        String idCorrelacion = MDC.get(FiltroCorrelacion.CLAVE_MDC_ID_CORRELACION);
        OffsetDateTime ahora = OffsetDateTime.now(reloj);
        List<Object[]> filas = new ArrayList<>();
        for (EventoARegistrar evento : eventos) {
            String detallesJson = serializarDetalles(evento.detalles());
            if (detallesJson != null && detallesJson.length() > MAXIMO_CARACTERES_DETALLES_EN_LOTE) {
                persistir(evento);
                continue;
            }
            long idResultado = servicioCatalogos.idEstado("EVENTO_AUDITORIA", "RESULTADO",
                    evento.resultado().name());
            filas.add(new Object[] { evento.modulo(), evento.tipoEntidad(), evento.idEntidad(), evento.idGrupo(),
                    evento.idUsuarioActor(), evento.codigoAccion(), ahora, idResultado, idCorrelacion,
                    detallesJson });
        }
        if (filas.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(INSERTAR_EN_LOTE, filas, filas.size(), (sentencia, fila) -> {
            sentencia.setString(1, (String) fila[0]);
            sentencia.setString(2, (String) fila[1]);
            sentencia.setString(3, (String) fila[2]);
            enlazarNumero(sentencia, 4, (Long) fila[3]);
            enlazarNumero(sentencia, 5, (Long) fila[4]);
            sentencia.setString(6, (String) fila[5]);
            sentencia.setObject(7, fila[6]);
            sentencia.setLong(8, (Long) fila[7]);
            sentencia.setString(9, (String) fila[8]);
            sentencia.setString(10, (String) fila[9]);
        });
    }

    private static void enlazarNumero(PreparedStatement sentencia, int posicion, Long valor) throws SQLException {
        if (valor == null) {
            sentencia.setNull(posicion, Types.NUMERIC);
        } else {
            sentencia.setLong(posicion, valor);
        }
    }

    private void persistir(EventoARegistrar evento) {
        long idResultado = servicioCatalogos.idEstado("EVENTO_AUDITORIA", "RESULTADO", evento.resultado().name());
        String idCorrelacion = MDC.get(FiltroCorrelacion.CLAVE_MDC_ID_CORRELACION);
        String detallesJson = serializarDetalles(evento.detalles());

        EventoAuditoria entidad = new EventoAuditoria(
                evento.modulo(),
                evento.tipoEntidad(),
                evento.idEntidad(),
                evento.idGrupo(),
                evento.idUsuarioActor(),
                evento.codigoAccion(),
                OffsetDateTime.now(reloj),
                idResultado,
                idCorrelacion,
                detallesJson);

        repositorio.save(entidad);
    }

    private String serializarDetalles(Map<String, Object> detalles) {
        if (detalles == null) {
            return null;
        }
        return jsonMapper.writeValueAsString(FiltroDatosSensibles.filtrar(detalles));
    }
}
