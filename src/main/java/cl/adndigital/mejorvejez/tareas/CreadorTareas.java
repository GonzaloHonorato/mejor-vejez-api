package cl.adndigital.mejorvejez.tareas;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import cl.adndigital.mejorvejez.catalogos.RespuestaOpcion;
import cl.adndigital.mejorvejez.catalogos.ServicioCatalogos;
import cl.adndigital.mejorvejez.catalogos.TipoCatalogo;
import cl.adndigital.mejorvejez.comun.CargaUnica;
import cl.adndigital.mejorvejez.comun.TextoAcotado;
import cl.adndigital.mejorvejez.grupos.RepositorioIntegranteGrupo;
import cl.adndigital.mejorvejez.planificacion.CatalogoDiasSemana;
import cl.adndigital.mejorvejez.planificacion.DetallePlan;
import cl.adndigital.mejorvejez.planificacion.PlanMedicamentos;
import cl.adndigital.mejorvejez.planificacion.RepositorioDetallePlan;
import cl.adndigital.mejorvejez.planificacion.RepositorioPlanMedicamentos;

/**
 * Reserva ocurrencias y crea las tareas de MEDICAMENTOS a partir de ellas
 * (HU-05, reglas 3, 4, 6, 7 y 9 de la Fase 4). Lo usan el generador diario
 * ({@link GeneradorPorPlan} en la fase A, {@link ServicioGeneracionTareas} en
 * la fase B) y el recálculo tras un cambio de plan (Tarea 4).
 *
 * <p>{@link #reservarSiLibre} y {@link #crearTarea} participan en la
 * transacción del llamador, que debe tener el plan bloqueado ({@code
 * RepositorioPlanMedicamentos.bloquearPorId}, regla 6). {@link
 * #crearDesdeOcurrencia} abre su propia transacción ({@code REQUIRES_NEW},
 * fase B) y bloquea el plan ella misma.
 */
@Component
public class CreadorTareas {

    /** Motivo de la asignación automática al responsable predeterminado (regla 9). */
    static final String MOTIVO_RESPONSABLE_PREDETERMINADO = "Responsable predeterminado del plan";

    private static final int LARGO_MAXIMO_TITULO = 200;
    private static final int LARGO_MAXIMO_DESCRIPCION = 1000;
    private static final String ACTIVO = "ACTIVO";
    /** Ids por consulta {@code IN} (Oracle admite hasta 1000). */
    private static final int MAXIMO_IDS_POR_CONSULTA = 500;

    private final RepositorioOcurrenciaPlanificada repositorioOcurrencias;
    private final RepositorioTareaCuidado repositorioTareas;
    private final RepositorioAsignacionTarea repositorioAsignaciones;
    private final RepositorioPlanMedicamentos repositorioPlanes;
    private final RepositorioDetallePlan repositorioDetalles;
    private final VerificadorVigencia verificador;
    private final RepositorioIntegranteGrupo repositorioIntegrantes;
    private final RepositorioConsultaGeneracion consultaGeneracion;
    private final PlanificadorOcurrencias planificador;
    private final CatalogoDiasSemana catalogoDias;
    private final ServicioCatalogos servicioCatalogos;
    private final InsercionTareasEnLote insercionEnLote;
    private final Clock reloj;

    /**
     * Descripción de cada unidad de dosis por id, cargada en el primer uso:
     * el catálogo lo siembra {@code V2__catalogos.sql} y no cambia en
     * caliente (misma premisa y carga idempotente que {@code
     * CatalogoDiasSemana}), publicada de forma segura con {@link CargaUnica}.
     */
    private final CargaUnica<Map<Long, String>> unidadesDosis = new CargaUnica<>(this::cargarUnidadesDosis);

    public CreadorTareas(RepositorioOcurrenciaPlanificada repositorioOcurrencias,
            RepositorioTareaCuidado repositorioTareas, RepositorioAsignacionTarea repositorioAsignaciones,
            RepositorioPlanMedicamentos repositorioPlanes, RepositorioDetallePlan repositorioDetalles,
            VerificadorVigencia verificador, RepositorioIntegranteGrupo repositorioIntegrantes,
            RepositorioConsultaGeneracion consultaGeneracion,
            PlanificadorOcurrencias planificador, CatalogoDiasSemana catalogoDias,
            ServicioCatalogos servicioCatalogos, InsercionTareasEnLote insercionEnLote, Clock reloj) {
        this.repositorioOcurrencias = repositorioOcurrencias;
        this.repositorioTareas = repositorioTareas;
        this.repositorioAsignaciones = repositorioAsignaciones;
        this.repositorioPlanes = repositorioPlanes;
        this.repositorioDetalles = repositorioDetalles;
        this.verificador = verificador;
        this.repositorioIntegrantes = repositorioIntegrantes;
        this.consultaGeneracion = consultaGeneracion;
        this.planificador = planificador;
        this.catalogoDias = catalogoDias;
        this.servicioCatalogos = servicioCatalogos;
        this.insercionEnLote = insercionEnLote;
        this.reloj = reloj;
    }

    /**
     * Ocupación de todos los turnos de {@code [desde, hasta)} de los detalles
     * indicados, en una sola consulta por cada 500 detalles (límite de
     * {@code IN} de Oracle: 1000). Participa en la transacción del llamador,
     * que debe tener bloqueado el plan de esos detalles (regla 6). Si la
     * transacción tiene cambios pendientes sobre ocurrencias o tareas,
     * Hibernate los escribe antes de la consulta (auto-flush), así que la
     * foto ya los incluye.
     */
    OcupacionTurnos cargarOcupacion(Collection<Long> idsDetalle, OffsetDateTime desde, OffsetDateTime hasta) {
        OcupacionTurnos ocupacion = new OcupacionTurnos();
        if (idsDetalle.isEmpty() || !desde.isBefore(hasta)) {
            return ocupacion;
        }
        long idPlanificada = estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_PLANIFICADA);
        long idError = estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_ERROR);
        long idTareaCreada = estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_TAREA_CREADA);
        long idTareaCancelada = estadoTarea(CodigosTareas.ESTADO_TAREA_CANCELADA);
        List<Long> ids = List.copyOf(idsDetalle);
        for (int i = 0; i < ids.size(); i += MAXIMO_IDS_POR_CONSULTA) {
            List<Long> lote = ids.subList(i, Math.min(i + MAXIMO_IDS_POR_CONSULTA, ids.size()));
            for (Object[] fila : repositorioOcurrencias.turnosDeLaVentana(lote, desde, hasta)) {
                long idDetalle = ((Number) fila[0]).longValue();
                OffsetDateTime horario = (OffsetDateTime) fila[1];
                long idEstado = ((Number) fila[2]).longValue();
                Long idEstadoTarea = fila[3] == null ? null : ((Number) fila[3]).longValue();
                // Regla 4: ocupa si está abierta (PLANIFICADA o ERROR), o si
                // tiene tarea creada y esa tarea no está CANCELADA.
                boolean ocupa = idEstado == idPlanificada || idEstado == idError
                        || (idEstado == idTareaCreada && idEstadoTarea != null
                                && idEstadoTarea != idTareaCancelada);
                ocupacion.agregar(idDetalle, horario, ocupa);
            }
        }
        return ocupacion;
    }

    /**
     * Si el turno (detalle + instante) está libre, inserta una ocurrencia
     * {@code PLANIFICADA} con la revisión siguiente (reglas 3 y 4). Un turno
     * está ocupado si tiene una ocurrencia PLANIFICADA o ERROR, o una
     * TAREA_CREADA cuya tarea no está CANCELADA. Un turno ya pasado
     * ({@code horario < ahora}) nunca se reserva (ruling final de F4 sobre
     * la regla 4; HU-05 habla de ocurrencias futuras): nacería atrasada y,
     * si es de MEDICAMENTOS, no se podría cancelar. Las PLANIFICADA o ERROR
     * ya reservadas de un turno pasado las sigue procesando la fase B: son
     * reintentos legítimos. Participa en la transacción del llamador, que
     * debe tener el plan bloqueado.
     *
     * @param ocupacion ocupación de la ventana que contiene {@code horario},
     *                  cargada en esta misma transacción con {@link
     *                  #cargarOcupacion}; se le anota la reserva nueva.
     * @return la ocurrencia nueva, o vacío si el turno ya pasó o estaba
     *         ocupado.
     */
    public Optional<OcurrenciaPlanificada> reservarSiLibre(DetallePlan d, PlanMedicamentos p,
            OffsetDateTime horario, OffsetDateTime ahora, OcupacionTurnos ocupacion) {
        if (horario.isBefore(ahora)) {
            return Optional.empty();
        }
        long idDetalle = d.getIdDetallePlan();
        if (ocupacion.ocupado(idDetalle, horario)) {
            return Optional.empty();
        }
        int revision = ocupacion.existentes(idDetalle, horario) + 1;
        OcurrenciaPlanificada ocurrencia = new OcurrenciaPlanificada(idDetalle, p.getIdAdultoMayor(),
                p.getIdGrupo(), horario, PlanificadorOcurrencias.clave(idDetalle, horario, revision),
                estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_PLANIFICADA), ahora);
        OcurrenciaPlanificada guardada = repositorioOcurrencias.save(ocurrencia);
        ocupacion.registrarReserva(idDetalle, horario);
        return Optional.of(guardada);
    }

    /**
     * Crea la tarea PENDIENTE de la ocurrencia (con su misma clave), la
     * asigna al responsable predeterminado del detalle si sigue siendo
     * integrante ACTIVO del grupo (regla 9; si no, queda sin asignar) y deja
     * la ocurrencia en TAREA_CREADA vinculada a ella. No escribe historial
     * (regla 9: no hay usuario de sistema). Participa en la transacción del
     * llamador, que debe tener el plan bloqueado.
     */
    public TareaCuidado crearTarea(DetallePlan d, PlanMedicamentos p, OcurrenciaPlanificada o,
            OffsetDateTime ahora) {
        return crearTarea(d, p, o, ahora, responsableActivo(d, p));
    }

    /**
     * Igual que {@link #crearTarea(DetallePlan, PlanMedicamentos,
     * OcurrenciaPlanificada, OffsetDateTime)}, con el responsable ya
     * resuelto por {@link #responsableActivo} (vacío: queda sin asignar).
     * Sirve para crear varias tareas del mismo detalle en una transacción
     * consultando la membresía del responsable una sola vez.
     */
    TareaCuidado crearTarea(DetallePlan d, PlanMedicamentos p, OcurrenciaPlanificada o, OffsetDateTime ahora,
            Optional<Long> idResponsableActivo) {
        TareaCuidado tarea = repositorioTareas.save(TareaCuidado.deMedicamento(o.getClaveOcurrencia(),
                p.getIdGrupo(), p.getIdAdultoMayor(), d.getIdDetallePlan(), titulo(d), descripcion(d),
                o.getFechaHorario(), estadoTarea(CodigosTareas.ESTADO_TAREA_PENDIENTE), ahora));
        idResponsableActivo.ifPresent(idResponsable -> asignar(tarea, p, idResponsable, ahora));
        o.vincularTarea(tarea.getIdTarea(), estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_TAREA_CREADA));
        repositorioOcurrencias.save(o);
        return tarea;
    }

    /**
     * Para el recálculo (regla 8): reserva los turnos libres de {@code
     * horarios} y crea su tarea PENDIENTE, con la asignación al responsable
     * predeterminado si sigue ACTIVO (regla 9) — el mismo resultado que
     * {@link #reservarSiLibre} + {@link #crearTarea} por turno, pero en lotes
     * JDBC ({@link InsercionTareasEnLote}): 4 viajes a la base en vez de 3
     * por tarea. La ocurrencia nace directamente en TAREA_CREADA vinculada a
     * su tarea (antes nacía PLANIFICADA y se actualizaba en la misma
     * transacción: el estado confirmado es el mismo). Participa en la
     * transacción del llamador, que debe tener el plan bloqueado.
     *
     * @param ocupacion ocupación de la ventana que contiene los horarios,
     *                  cargada en esta transacción; se le anotan las reservas.
     * @return cuántas tareas creó.
     */
    int crearEnLote(DetallePlan d, PlanMedicamentos p, List<OffsetDateTime> horarios, OffsetDateTime ahora,
            OcupacionTurnos ocupacion) {
        long idDetalle = d.getIdDetallePlan();
        long idPendiente = estadoTarea(CodigosTareas.ESTADO_TAREA_PENDIENTE);
        String titulo = titulo(d);
        String descripcion = descripcion(d);
        List<TareaCuidado> tareas = new ArrayList<>();
        List<OcurrenciaPlanificada> ocurrencias = new ArrayList<>();
        for (OffsetDateTime horario : horarios) {
            if (horario.isBefore(ahora) || ocupacion.ocupado(idDetalle, horario)) {
                continue;
            }
            String clave = PlanificadorOcurrencias.clave(idDetalle, horario,
                    ocupacion.existentes(idDetalle, horario) + 1);
            ocupacion.registrarReserva(idDetalle, horario);
            ocurrencias.add(new OcurrenciaPlanificada(idDetalle, p.getIdAdultoMayor(), p.getIdGrupo(), horario,
                    clave, estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_PLANIFICADA), ahora));
            tareas.add(TareaCuidado.deMedicamento(clave, p.getIdGrupo(), p.getIdAdultoMayor(), idDetalle, titulo,
                    descripcion, horario, idPendiente, ahora));
        }
        if (tareas.isEmpty()) {
            return 0;
        }
        Map<String, Long> idsTarea = insercionEnLote.insertarTareas(tareas);
        long idTareaCreada = estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_TAREA_CREADA);
        ocurrencias.forEach(o -> o.vincularTarea(idsTarea.get(o.getClaveOcurrencia()), idTareaCreada));
        insercionEnLote.insertarOcurrencias(ocurrencias);
        Optional<Long> idResponsable = responsableActivo(d, p);
        if (idResponsable.isPresent()) {
            long idAsignador = p.getIdUsuarioActualizacion() != null ? p.getIdUsuarioActualizacion()
                    : p.getIdUsuarioCreador();
            long idAsignacionActiva = servicioCatalogos.idEstado(CodigosTareas.TABLA_ASIGNACION_TAREA,
                    CodigosTareas.CAMPO_ESTADO, CodigosTareas.ESTADO_ASIGNACION_ACTIVO);
            insercionEnLote.insertarAsignaciones(tareas.stream()
                    .map(t -> new AsignacionTarea(idsTarea.get(t.getClaveOcurrencia()), p.getIdGrupo(),
                            idResponsable.get(), idAsignador, MOTIVO_RESPONSABLE_PREDETERMINADO,
                            idAsignacionActiva, ahora))
                    .toList());
        }
        return tareas.size();
    }

    /**
     * Fase B del generador para una ocurrencia, en su propia transacción
     * ({@code REQUIRES_NEW}): bloquea el plan del detalle de la ocurrencia y
     * recién entonces la lee (regla 6), así que ve el último estado
     * confirmado aunque otra corrida la haya procesado mientras esperaba el
     * bloqueo.
     * <ul>
     * <li>ya no está PLANIFICADA ni ERROR → {@code false} (otra corrida la
     * procesó);</li>
     * <li>plan, detalle, adulto o grupo no están ACTIVO, o el turno ya no es
     * esperado según la programación vigente → CANCELADA, {@code
     * false};</li>
     * <li>ya existe una tarea con su clave → se vincula a ella, {@code
     * false};</li>
     * <li>si no → {@link #crearTarea}, {@code true}.</li>
     * </ul>
     *
     * @return {@code true} solo si creó una tarea nueva.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean crearDesdeOcurrencia(long idOcurrencia) {
        Optional<Long> idPlan = consultaGeneracion.planDeOcurrencia(idOcurrencia);
        if (idPlan.isEmpty()) {
            return false;
        }
        PlanMedicamentos plan = repositorioPlanes.bloquearPorId(idPlan.get()).orElse(null);
        OcurrenciaPlanificada ocurrencia = repositorioOcurrencias.findById(idOcurrencia).orElse(null);
        if (plan == null || ocurrencia == null || !estaAbierta(ocurrencia)) {
            return false;
        }
        DetallePlan detalle = repositorioDetalles.findById(ocurrencia.getIdDetallePlan()).orElseThrow();
        if (!corresponde(plan, detalle, ocurrencia.getFechaHorario())) {
            ocurrencia.cambiarEstado(estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_CANCELADA));
            repositorioOcurrencias.save(ocurrencia);
            return false;
        }
        Optional<TareaCuidado> existente = repositorioTareas.findByClaveOcurrencia(ocurrencia.getClaveOcurrencia());
        if (existente.isPresent()) {
            ocurrencia.vincularTarea(existente.get().getIdTarea(),
                    estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_TAREA_CREADA));
            repositorioOcurrencias.save(ocurrencia);
            return false;
        }
        crearTarea(detalle, plan, ocurrencia, OffsetDateTime.now(reloj));
        return true;
    }

    /** {@code nombreMedicamento} + {@code " " + concentracion} si la hay, truncado a 200 (bytes UTF-8, {@link TextoAcotado}). */
    public String titulo(DetallePlan d) {
        String titulo = d.getNombreMedicamento();
        if (tieneTexto(d.getConcentracion())) {
            titulo += " " + d.getConcentracion().strip();
        }
        return TextoAcotado.truncarABytes(titulo, LARGO_MAXIMO_TITULO);
    }

    /**
     * {@code "Dosis: " + dosis + " " + unidad} + {@code ". " +
     * instrucciones} si las hay, truncado a 1000 (bytes UTF-8, {@link
     * TextoAcotado}). Ejemplo: {@code "Dosis: 1.5 Comprimido. Con comida"}.
     * Si la unidad ya no está activa en el catálogo, se omite.
     */
    public String descripcion(DetallePlan d) {
        StringBuilder descripcion = new StringBuilder("Dosis: ")
                .append(d.getDosisCantidad().stripTrailingZeros().toPlainString());
        String unidad = unidadesDosis().get(d.getIdUnidadDosis());
        if (unidad != null) {
            descripcion.append(' ').append(unidad);
        }
        if (tieneTexto(d.getInstrucciones())) {
            descripcion.append(". ").append(d.getInstrucciones().strip());
        }
        return TextoAcotado.truncarABytes(descripcion.toString(), LARGO_MAXIMO_DESCRIPCION);
    }

    /**
     * Si la ocurrencia de {@code horario} sigue correspondiendo: plan,
     * detalle, adulto y grupo ACTIVO, y la programación vigente del detalle
     * la espera ({@link PlanificadorOcurrencias#esperado}).
     */
    private boolean corresponde(PlanMedicamentos plan, DetallePlan detalle, OffsetDateTime horario) {
        boolean todoActivo = verificador.planAdultoYGrupoActivos(plan) && verificador.detalleActivo(detalle);
        return todoActivo && ProgramacionDetalle.de(detalle, plan, catalogoDias)
                .map(programacion -> planificador.esperado(programacion, horario))
                .orElse(false);
    }

    /**
     * El responsable predeterminado del detalle si sigue siendo integrante
     * ACTIVO del grupo del plan (regla 9); vacío si no tiene o ya no lo es.
     */
    Optional<Long> responsableActivo(DetallePlan d, PlanMedicamentos p) {
        Long idResponsable = d.getIdResponsablePredeterminado();
        if (idResponsable == null) {
            return Optional.empty();
        }
        long idIntegranteActivo = idActivo("INTEGRANTE_GRUPO");
        boolean esIntegranteActivo = repositorioIntegrantes.findByIdGrupoAndIdUsuario(p.getIdGrupo(), idResponsable)
                .filter(integrante -> integrante.getIdEstado() == idIntegranteActivo)
                .isPresent();
        return esIntegranteActivo ? Optional.of(idResponsable) : Optional.empty();
    }

    private void asignar(TareaCuidado tarea, PlanMedicamentos p, long idResponsable, OffsetDateTime ahora) {
        long idAsignador = p.getIdUsuarioActualizacion() != null ? p.getIdUsuarioActualizacion()
                : p.getIdUsuarioCreador();
        repositorioAsignaciones.save(new AsignacionTarea(tarea.getIdTarea(), p.getIdGrupo(), idResponsable,
                idAsignador, MOTIVO_RESPONSABLE_PREDETERMINADO,
                servicioCatalogos.idEstado(CodigosTareas.TABLA_ASIGNACION_TAREA, CodigosTareas.CAMPO_ESTADO,
                        CodigosTareas.ESTADO_ASIGNACION_ACTIVO),
                ahora));
    }

    private boolean estaAbierta(OcurrenciaPlanificada o) {
        long idEstado = o.getIdEstado();
        return idEstado == estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_PLANIFICADA)
                || idEstado == estadoOcurrencia(CodigosTareas.ESTADO_OCURRENCIA_ERROR);
    }

    private Map<Long, String> unidadesDosis() {
        return unidadesDosis.obtener();
    }

    private Map<Long, String> cargarUnidadesDosis() {
        return servicioCatalogos.listarOpciones(TipoCatalogo.UNIDAD_DOSIS).stream()
                .collect(Collectors.toUnmodifiableMap(RespuestaOpcion::idOpcion, RespuestaOpcion::descripcion));
    }

    private long estadoOcurrencia(String codigo) {
        return servicioCatalogos.idEstado(CodigosTareas.TABLA_OCURRENCIA_PLANIFICADA, CodigosTareas.CAMPO_ESTADO,
                codigo);
    }

    private long estadoTarea(String codigo) {
        return servicioCatalogos.idEstado(CodigosTareas.TABLA_TAREA_CUIDADO, CodigosTareas.CAMPO_ESTADO, codigo);
    }

    private long idActivo(String tabla) {
        return servicioCatalogos.idEstado(tabla, CodigosTareas.CAMPO_ESTADO, ACTIVO);
    }

    private static boolean tieneTexto(String texto) {
        return texto != null && !texto.isBlank();
    }
}
