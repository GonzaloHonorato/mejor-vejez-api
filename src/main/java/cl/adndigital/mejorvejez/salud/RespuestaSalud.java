package cl.adndigital.mejorvejez.salud;

/**
 * Cuerpo público de {@code GET /api/salud} (hallazgo O-09 de la auditoría):
 * solo el estado general y el de la base de datos. No expone el nombre del
 * servicio, la versión, la hora del servidor ni la latencia de la base, que
 * le sirven a un atacante para perfilar la plataforma y no a quien usa la
 * página {@code /estado}.
 *
 * @param estado    {@code DISPONIBLE} | {@code DEGRADADO}.
 * @param baseDatos estado de la base: {@code DISPONIBLE} | {@code NO_DISPONIBLE}.
 */
public record RespuestaSalud(String estado, Componente baseDatos) {

    /** Estado de un componente: {@code DISPONIBLE} | {@code NO_DISPONIBLE}. */
    public record Componente(String estado) {
    }
}
