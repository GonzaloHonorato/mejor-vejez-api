package cl.adndigital.mejorvejez.tareas;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RepositorioOcurrenciaPlanificada extends JpaRepository<OcurrenciaPlanificada, Long> {

    /**
     * Todas las ocurrencias (cualquier estado o revisión) de los detalles
     * indicados con horario en {@code [desde, hasta)}, como filas {@code
     * [idDetallePlan, fechaHorario, idEstado de la ocurrencia, idEstado de su
     * tarea (o null)]}: con ellas {@link CreadorTareas#cargarOcupacion} decide
     * en memoria, para todos los turnos de la ventana, lo que antes eran dos
     * consultas por turno (cuántas ocurrencias tiene y si está ocupado según
     * la regla 4). Debe llamarse con el plan bloqueado (regla 6), para que la
     * decisión quede dentro de la transacción que lo bloquea.
     */
    @Query("SELECT o.idDetallePlan, o.fechaHorario, o.idEstado, t.idEstado FROM OcurrenciaPlanificada o "
            + "LEFT JOIN TareaCuidado t ON t.idTarea = o.idTarea "
            + "WHERE o.idDetallePlan IN :idsDetalle AND o.fechaHorario >= :desde AND o.fechaHorario < :hasta")
    List<Object[]> turnosDeLaVentana(@Param("idsDetalle") Collection<Long> idsDetalle,
            @Param("desde") OffsetDateTime desde, @Param("hasta") OffsetDateTime hasta);

    /** Ocurrencias del detalle posteriores al instante indicado, por horario ascendente (p. ej. para regenerar). */
    List<OcurrenciaPlanificada> findByIdDetallePlanAndFechaHorarioAfterOrderByFechaHorario(long idDetallePlan,
            OffsetDateTime fechaHorario);

    /**
     * Ids de las ocurrencias de la ventana {@code [desde, hasta)} que están
     * en alguno de los estados indicados (normalmente {@code PLANIFICADA} y
     * {@code ERROR}), filtradas por grupo cuando {@code idGrupo} no es
     * {@code null} (las pruebas del generador siempre deben pasarlo; la
     * corrida global es la única excepción, Fase 4 restricciones globales).
     * Ordenadas por horario: la fase B del generador las procesa en ese
     * orden, una transacción {@code REQUIRES_NEW} por ocurrencia.
     */
    @Query("SELECT o.idOcurrencia FROM OcurrenciaPlanificada o "
            + "WHERE o.fechaHorario >= :desde AND o.fechaHorario < :hasta AND o.idEstado IN :idsEstado "
            + "AND (:idGrupo IS NULL OR o.idGrupo = :idGrupo) ORDER BY o.fechaHorario")
    List<Long> idsPorProcesar(@Param("desde") OffsetDateTime desde, @Param("hasta") OffsetDateTime hasta,
            @Param("idsEstado") List<Long> idsEstado, @Param("idGrupo") Long idGrupo);
}
