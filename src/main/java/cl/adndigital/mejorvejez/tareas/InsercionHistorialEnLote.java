package cl.adndigital.mejorvejez.tareas;

import java.sql.Types;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Inserta varias filas de {@code HISTORIAL_ESTADO_TAREA} en un solo lote
 * JDBC (un viaje a la base). Hibernate no agrupa los {@code INSERT} de
 * entidades con id {@code IDENTITY} (necesita el id de cada fila al
 * insertarla), así que el recálculo que cancela N tareas pagaba N viajes
 * solo por el historial; en producción cada viaje cuesta ~230 ms. El
 * historial es de solo inserción (trigger {@code
 * TRG_HISTORIAL_TAREA_INMUTABLE}) y nadie necesita el id generado, así que
 * escribirlo sin pasar por Hibernate es seguro. Dentro de una transacción
 * JPA, {@link JdbcTemplate} usa la misma conexión (el {@code
 * JpaTransactionManager} la expone a JDBC): el lote confirma o revierte con
 * el resto de la transacción.
 */
// @Component y no @Repository: JdbcTemplate ya traduce las SQLException, y
// @Repository volvería a envolver cualquier otra excepción del llamador.
@Component
class InsercionHistorialEnLote {

    private static final String INSERTAR = "INSERT INTO HISTORIAL_ESTADO_TAREA "
            + "(ID_TAREA, ID_ESTADO_ANTERIOR, ID_ESTADO_NUEVO, ID_USUARIO_CAMBIO, FECHA_CAMBIO, OBSERVACION) "
            + "VALUES (?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbc;

    InsercionHistorialEnLote(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserta las filas indicadas, en ese orden; no hace nada si la lista está vacía. */
    void insertar(List<HistorialEstadoTarea> filas) {
        if (filas.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(INSERTAR, filas, filas.size(), (sentencia, fila) -> {
            sentencia.setLong(1, fila.getIdTarea());
            if (fila.getIdEstadoAnterior() == null) {
                sentencia.setNull(2, Types.NUMERIC);
            } else {
                sentencia.setLong(2, fila.getIdEstadoAnterior());
            }
            sentencia.setLong(3, fila.getIdEstadoNuevo());
            sentencia.setLong(4, fila.getIdUsuarioCambio());
            sentencia.setObject(5, fila.getFechaCambio());
            sentencia.setString(6, fila.getObservacion());
        });
    }
}
