package cl.adndigital.mejorvejez.tareas;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * Foto en memoria de los turnos (detalle + instante) de una ventana: cuántas
 * ocurrencias tiene cada turno (cualquier estado o revisión) y si está
 * ocupado según la regla 4 de la Fase 4 (una ocurrencia {@code PLANIFICADA} o
 * {@code ERROR}, o una {@code TAREA_CREADA} cuya tarea no está {@code
 * CANCELADA}). La arma {@link CreadorTareas#cargarOcupacion} con UNA sola
 * consulta para todos los detalles y turnos de la ventana, en vez de dos
 * consultas por turno: en producción cada viaje a la base cuesta ~230 ms y
 * una ventana de 7 días con 2 medicamentos de 3 tomas son 42 turnos.
 *
 * <p>Solo es válida dentro de la transacción que la cargó y con el plan
 * bloqueado (regla 6): nadie más puede reservar turnos de ese plan mientras
 * tanto. Las reservas que hace la propia transacción se anotan con {@link
 * #registrarReserva}. Turnos fuera de la ventana cargada cuentan como vacíos:
 * el llamador debe consultar solo instantes dentro de ella.
 */
final class OcupacionTurnos {

    private final Map<Long, Map<Instant, Turno>> turnosPorDetalle = new HashMap<>();

    private static final class Turno {
        private int existentes;
        private boolean ocupado;
    }

    /** Agrega una ocurrencia ya existente del turno ({@code ocupa}: si por sí sola lo deja ocupado). */
    void agregar(long idDetalle, OffsetDateTime horario, boolean ocupa) {
        Turno turno = turno(idDetalle, horario);
        turno.existentes++;
        turno.ocupado |= ocupa;
    }

    /** Cuántas ocurrencias tiene el turno, en cualquier estado o revisión. */
    int existentes(long idDetalle, OffsetDateTime horario) {
        Turno turno = buscar(idDetalle, horario);
        return turno == null ? 0 : turno.existentes;
    }

    /** Si el turno está ocupado (regla 4). */
    boolean ocupado(long idDetalle, OffsetDateTime horario) {
        Turno turno = buscar(idDetalle, horario);
        return turno != null && turno.ocupado;
    }

    /** Anota la ocurrencia {@code PLANIFICADA} que esta transacción acaba de reservar en el turno. */
    void registrarReserva(long idDetalle, OffsetDateTime horario) {
        agregar(idDetalle, horario, true);
    }

    private Turno buscar(long idDetalle, OffsetDateTime horario) {
        Map<Instant, Turno> turnos = turnosPorDetalle.get(idDetalle);
        return turnos == null ? null : turnos.get(horario.toInstant());
    }

    private Turno turno(long idDetalle, OffsetDateTime horario) {
        return turnosPorDetalle.computeIfAbsent(idDetalle, id -> new HashMap<>())
                .computeIfAbsent(horario.toInstant(), instante -> new Turno());
    }
}
