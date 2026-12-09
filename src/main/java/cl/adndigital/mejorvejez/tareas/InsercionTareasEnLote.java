package cl.adndigital.mejorvejez.tareas;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import cl.adndigital.mejorvejez.comun.ConvertidorSiNo;

/**
 * Inserta en lotes JDBC las tareas de medicamentos, sus ocurrencias y sus
 * asignaciones que crea el recálculo tras un cambio de plan (regla 8).
 * Motivo: Hibernate no agrupa los {@code INSERT} de entidades con id {@code
 * IDENTITY} (necesita el id de cada fila al insertarla), así que crear N
 * tareas costaba 3·N viajes a la base (tarea, ocurrencia y asignación), y en
 * producción cada viaje cuesta ~230 ms. En lote son 4 viajes: las tareas,
 * la lectura de sus ids por {@code CLAVE_OCURRENCIA} (única, {@code
 * UQ_TAREA_CLAVE_OCURRENCIA}), las ocurrencias ya vinculadas a su tarea y
 * las asignaciones.
 *
 * <p>Escribe exactamente las mismas columnas que mapean {@link
 * TareaCuidado}, {@link OcurrenciaPlanificada} y {@link AsignacionTarea}
 * (los valores salen de las mismas entidades, construidas sin persistir), y
 * participa en la transacción JPA del llamador (el {@code
 * JpaTransactionManager} expone su conexión a JDBC). Las filas no quedan en
 * el contexto de persistencia de Hibernate: quien las necesite en la misma
 * transacción debe consultarlas (como hace {@link
 * CreadorTareas#cargarOcupacion}).
 */
// @Component y no @Repository: JdbcTemplate ya traduce las SQLException, y
// @Repository volvería a envolver cualquier otra excepción del llamador.
@Component
class InsercionTareasEnLote {

    private static final int MAXIMO_IDS_POR_CONSULTA = 500;

    private static final String INSERTAR_TAREA = "INSERT INTO TAREA_CUIDADO (TIPO_TAREA, CLAVE_OCURRENCIA, "
            + "ID_GRUPO, ID_ADULTO_MAYOR, ID_DETALLE_PLAN, TITULO_TAREA, DESCRIPCION_TAREA, FECHA_HORARIO, "
            + "GENERA_ALERTA, MINUTOS_TOLERANCIA, ID_ESTADO, OBSERVACION_CIERRE, ID_USUARIO_CONFIRMADOR, "
            + "FECHA_CONFIRMACION, MOTIVO_CANCELACION, FECHA_CREACION, FECHA_ACTUALIZACION) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String INSERTAR_OCURRENCIA = "INSERT INTO OCURRENCIA_PLANIFICADA (ID_DETALLE_PLAN, "
            + "ID_ADULTO_MAYOR, ID_GRUPO, FECHA_HORARIO, CLAVE_OCURRENCIA, ID_ESTADO, ID_TAREA, FECHA_CREACION) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String INSERTAR_ASIGNACION = "INSERT INTO ASIGNACION_TAREA (ID_TAREA, ID_GRUPO, "
            + "ID_USUARIO_ASIGNADO, ID_USUARIO_ASIGNADOR, FECHA_ASIGNACION, FECHA_TERMINO, ID_ESTADO, MOTIVO) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

    private final NamedParameterJdbcTemplate jdbc;
    private final ConvertidorSiNo convertidorSiNo = new ConvertidorSiNo();

    InsercionTareasEnLote(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserta las tareas (sin id) y devuelve el id generado de cada una, por
     * clave de ocurrencia.
     */
    Map<String, Long> insertarTareas(List<TareaCuidado> tareas) {
        if (tareas.isEmpty()) {
            return Map.of();
        }
        jdbc.getJdbcTemplate().batchUpdate(INSERTAR_TAREA, tareas, tareas.size(), (s, t) -> {
            s.setString(1, t.getTipoTarea());
            s.setString(2, t.getClaveOcurrencia());
            s.setLong(3, t.getIdGrupo());
            s.setLong(4, t.getIdAdultoMayor());
            numero(s, 5, t.getIdDetallePlan());
            s.setString(6, t.getTituloTarea());
            s.setString(7, t.getDescripcionTarea());
            fecha(s, 8, t.getFechaHorario());
            s.setString(9, convertidorSiNo.convertToDatabaseColumn(t.getGeneraAlerta()));
            s.setInt(10, t.getMinutosTolerancia());
            s.setLong(11, t.getIdEstado());
            s.setString(12, t.getObservacionCierre());
            numero(s, 13, t.getIdUsuarioConfirmador());
            fecha(s, 14, t.getFechaConfirmacion());
            s.setString(15, t.getMotivoCancelacion());
            fecha(s, 16, t.getFechaCreacion());
            fecha(s, 17, t.getFechaActualizacion());
        });
        List<String> claves = tareas.stream().map(TareaCuidado::getClaveOcurrencia).toList();
        Map<String, Long> idsPorClave = new HashMap<>();
        for (int i = 0; i < claves.size(); i += MAXIMO_IDS_POR_CONSULTA) {
            List<String> lote = claves.subList(i, Math.min(i + MAXIMO_IDS_POR_CONSULTA, claves.size()));
            jdbc.query("SELECT ID_TAREA, CLAVE_OCURRENCIA FROM TAREA_CUIDADO WHERE CLAVE_OCURRENCIA IN (:claves)",
                    new MapSqlParameterSource("claves", lote),
                    fila -> {
                        idsPorClave.put(fila.getString("CLAVE_OCURRENCIA"), fila.getLong("ID_TAREA"));
                    });
        }
        return idsPorClave;
    }

    /** Inserta las ocurrencias (sin id), ya con su estado y su tarea. */
    void insertarOcurrencias(List<OcurrenciaPlanificada> ocurrencias) {
        if (ocurrencias.isEmpty()) {
            return;
        }
        jdbc.getJdbcTemplate().batchUpdate(INSERTAR_OCURRENCIA, ocurrencias, ocurrencias.size(), (s, o) -> {
            s.setLong(1, o.getIdDetallePlan());
            s.setLong(2, o.getIdAdultoMayor());
            s.setLong(3, o.getIdGrupo());
            fecha(s, 4, o.getFechaHorario());
            s.setString(5, o.getClaveOcurrencia());
            s.setLong(6, o.getIdEstado());
            numero(s, 7, o.getIdTarea());
            fecha(s, 8, o.getFechaCreacion());
        });
    }

    /** Inserta las asignaciones (sin id). */
    void insertarAsignaciones(List<AsignacionTarea> asignaciones) {
        if (asignaciones.isEmpty()) {
            return;
        }
        jdbc.getJdbcTemplate().batchUpdate(INSERTAR_ASIGNACION, asignaciones, asignaciones.size(), (s, a) -> {
            s.setLong(1, a.getIdTarea());
            s.setLong(2, a.getIdGrupo());
            s.setLong(3, a.getIdUsuarioAsignado());
            s.setLong(4, a.getIdUsuarioAsignador());
            fecha(s, 5, a.getFechaAsignacion());
            fecha(s, 6, a.getFechaTermino());
            s.setLong(7, a.getIdEstado());
            s.setString(8, a.getMotivo());
        });
    }

    private static void numero(PreparedStatement s, int posicion, Long valor) throws SQLException {
        if (valor == null) {
            s.setNull(posicion, Types.NUMERIC);
        } else {
            s.setLong(posicion, valor);
        }
    }

    private static void fecha(PreparedStatement s, int posicion, OffsetDateTime valor) throws SQLException {
        if (valor == null) {
            s.setNull(posicion, Types.TIMESTAMP_WITH_TIMEZONE);
        } else {
            s.setObject(posicion, valor);
        }
    }
}
