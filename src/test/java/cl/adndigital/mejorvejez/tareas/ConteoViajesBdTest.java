package cl.adndigital.mejorvejez.tareas;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import cl.adndigital.mejorvejez.ConfiguracionTestcontainers;
import cl.adndigital.mejorvejez.alertas.CodigosAlertas;
import cl.adndigital.mejorvejez.alertas.FixturaAlertas;
import cl.adndigital.mejorvejez.alertas.ServicioCierreAlertas;
import cl.adndigital.mejorvejez.alertas.SolicitudCerrarAlerta;
import cl.adndigital.mejorvejez.comun.ZonaNegocio;
import cl.adndigital.mejorvejez.planificacion.ServicioDetallesPlan;
import cl.adndigital.mejorvejez.planificacion.SolicitudGuardarDetalle;
import cl.adndigital.mejorvejez.tareas.FixturaGeneracion.Detalle;
import cl.adndigital.mejorvejez.tareas.FixturaGeneracion.Escenario;
import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.listener.MethodExecutionContext;
import net.ttddyy.dsproxy.listener.MethodExecutionListener;
import net.ttddyy.dsproxy.listener.QueryExecutionListener;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cuenta los viajes a la base de datos (round trips) de las cinco
 * operaciones que en producción resultaban lentas: el servidor de la app y
 * Oracle Autonomous están en continentes distintos (~230 ms por viaje), así
 * que el tiempo de cada operación es, en la práctica, viajes × 230 ms.
 *
 * <p>Un viaje es: cada sentencia ejecutada (Hibernate, {@code JdbcTemplate}
 * o un lote JDBC completo, que viaja en un solo paquete), cada {@code
 * commit}/{@code rollback}, y cada lectura adicional de filas cuando un
 * resultado excede el tamaño de lectura anticipada del driver ({@code
 * fetchSize}; Oracle trae 10 filas por viaje si no se configura otra cosa).
 * La validación de la conexión que hace Hikari al prestarla queda bajo el
 * proxy y no se cuenta (ver el informe de rendimiento).
 *
 * <p>Escenario realista: grupo con coordinador y dos colaboradores, un
 * adulto, un plan con 2 medicamentos de 3 tomas diarias (08:00, 14:00 y
 * 20:00) todos los días, con la ventana de 7 días ya generada (42 tareas,
 * asignadas al responsable predeterminado). El reloj es fijo (lunes
 * 2026-12-07 07:00, America/Santiago) para que los conteos no dependan de la
 * hora a la que corre la prueba.
 *
 * <p>Además de imprimir la tabla, fija un tope por operación: si un cambio
 * futuro vuelve a agregar viajes, la prueba falla y obliga a revisarlo.
 */
@SpringBootTest
@Import(ConfiguracionTestcontainers.class)
class ConteoViajesBdTest {

    /** Lunes. */
    private static final LocalDate HOY = LocalDate.of(2026, 12, 7);
    private static final OffsetDateTime INICIO = ZonedDateTime.of(HOY, LocalTime.MIDNIGHT, ZonaNegocio.ZONA)
            .toOffsetDateTime();
    private static final OffsetDateTime FIN = ZonedDateTime.of(HOY.plusDays(7), LocalTime.MIDNIGHT,
            ZonaNegocio.ZONA).toOffsetDateTime();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class Configuracion {

        @Bean
        @Primary
        Clock relojFijoDePrueba() {
            return Clock.fixed(HOY.atTime(7, 0).atZone(ZonaNegocio.ZONA).toInstant(), ZonaNegocio.ZONA);
        }

        @Bean
        static BeanPostProcessor contadorDeViajes() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String nombre) {
                    if (bean instanceof DataSource fuente && !(bean instanceof net.ttddyy.dsproxy.support.ProxyDataSource)) {
                        return ProxyDataSourceBuilder.create(fuente)
                                .name("conteo")
                                .listener(CONTADOR)
                                .methodListener(CONTADOR)
                                .proxyResultSet()
                                .build();
                    }
                    return bean;
                }
            };
        }
    }

    /** Contador global: la prueba corre en un solo hilo y lo reinicia antes de cada operación. */
    static final Contador CONTADOR = new Contador();

    @Autowired
    private ServicioGeneracionTareas servicioGeneracion;

    @Autowired
    private ServicioEstadoTareas servicioEstado;

    @Autowired
    private ServicioAsignacionTareas servicioAsignacion;

    @Autowired
    private ServicioCierreAlertas servicioCierreAlertas;

    @Autowired
    private ServicioDetallesPlan servicioDetalles;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void limpiarContexto() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void viajesPorOperacion() {
        FixturaGeneracion fixtura = new FixturaGeneracion(jdbcTemplate);
        FixturaAlertas fixturaAlertas = new FixturaAlertas(jdbcTemplate);

        Escenario e = fixtura.escenario(HOY, null);
        long idResponsable = fixtura.crearResponsable(e.idGrupo(), "ACTIVO");
        long idOtroColaborador = fixtura.crearResponsable(e.idGrupo(), "ACTIVO");
        List<LocalTime> tresTomas = List.of(LocalTime.of(8, 0), LocalTime.of(14, 0), LocalTime.of(20, 0));
        Detalle uno = new Detalle(HOY);
        uno.horas = tresTomas;
        uno.idResponsable = idResponsable;
        long idDetalleUno = fixtura.crearDetalle(e, uno);
        Detalle dos = new Detalle(HOY);
        dos.nombre = "Losartán";
        dos.concentracion = "50 mg";
        dos.horas = tresTomas;
        dos.idResponsable = idResponsable;
        long idDetalleDos = fixtura.crearDetalle(e, dos);

        // Ventana de 7 días ya generada (no se mide).
        RespuestaEjecucion primera = servicioGeneracion.ejecutar(INICIO, FIN, e.idGrupo());
        assertThat(primera.cantidadCreada()).isEqualTo(42);
        assertThat(fixtura.tareas(idDetalleUno)).hasSize(21);
        assertThat(fixtura.tareas(idDetalleDos)).hasSize(21);

        List<Long> tareasUno = fixtura.tareas(idDetalleUno).stream()
                .map(fila -> ((Number) fila.get("ID_TAREA")).longValue()).toList();
        long idCompletada = fixtura.idEstado("TAREA_CUIDADO", "COMPLETADA");
        long idAlerta = fixturaAlertas.crearAlertaDeTarea(e.idGrupo(), e.idAdulto(), tareasUno.get(0),
                CodigosAlertas.TIPO_ATRASO_TAREA, "ALERTA-CONTEO-" + tareasUno.get(0));
        SolicitudGuardarDetalle cambioHorario = solicitudCambioHorario(idDetalleUno,
                "{\"version\":1,\"tipo\":\"HORAS_FIJAS\",\"horas\":[\"09:00\",\"14:00\",\"21:00\"]}");

        // Calentamiento (no se mide): una vez cada operación sobre otros datos,
        // para medir el régimen estable de producción (cachés de catálogos ya
        // cargadas, sentencias ya preparadas), no la primera petición.
        autenticar(e.uidCoordinador());
        List<Long> tareasDos = fixtura.tareas(idDetalleDos).stream()
                .map(fila -> ((Number) fila.get("ID_TAREA")).longValue()).toList();
        servicioEstado.cambiarEstado(e.idGrupo(), tareasDos.get(1),
                new SolicitudCambiarEstadoTarea(idCompletada, "Tomado"));
        servicioAsignacion.asignar(e.idGrupo(), tareasDos.get(2),
                new SolicitudAsignarTarea(idOtroColaborador, "Cambio de turno"));
        long idAlertaCalentamiento = fixturaAlertas.crearAlertaDeTarea(e.idGrupo(), e.idAdulto(), tareasDos.get(0),
                CodigosAlertas.TIPO_ATRASO_TAREA, "ALERTA-CONTEO-" + tareasDos.get(0));
        servicioCierreAlertas.cerrar(e.idGrupo(), idAlertaCalentamiento, new SolicitudCerrarAlerta("Calentamiento"));
        servicioDetalles.actualizar(e.idGrupo(), e.idPlan(), idDetalleDos, solicitudCambioHorario(idDetalleDos,
                "{\"version\":1,\"tipo\":\"HORAS_FIJAS\",\"horas\":[\"08:00\",\"14:00\",\"21:00\"]}"));
        SecurityContextHolder.clearContext();

        Map<String, Medicion> mediciones = new LinkedHashMap<>();

        mediciones.put("Generación sin nada que crear (ejecutar del grupo)", medir(() -> {
            RespuestaEjecucion r = servicioGeneracion.ejecutar(INICIO, FIN, e.idGrupo());
            assertThat(r.cantidadCreada()).isZero();
            return r;
        }));

        autenticar(e.uidCoordinador());
        mediciones.put("POST tareas/{id}/estado (COMPLETADA)", medir(() -> servicioEstado.cambiarEstado(
                e.idGrupo(), tareasUno.get(1), new SolicitudCambiarEstadoTarea(idCompletada, "Tomado"))));

        mediciones.put("PUT tareas/{id}/asignacion (reasignar)", medir(() -> servicioAsignacion.asignar(
                e.idGrupo(), tareasUno.get(2), new SolicitudAsignarTarea(idOtroColaborador, "Cambio de turno"))));

        mediciones.put("POST alertas/{id}/cierre", medir(() -> servicioCierreAlertas.cerrar(e.idGrupo(),
                idAlerta, new SolicitudCerrarAlerta("Se resolvió en la visita"))));

        mediciones.put("PUT planes/{p}/detalles/{d} (cambia horario)", medir(() -> servicioDetalles.actualizar(
                e.idGrupo(), e.idPlan(), idDetalleUno, cambioHorario)));

        // El cambio de horario canceló las 14 tareas PENDIENTE de 08:00 y 20:00 y creó las 14 de 09:00 y
        // 21:00 (las de 14:00 siguen, una ya COMPLETADA): el recálculo hizo su trabajo de verdad.
        long canceladas = fixtura.tareas(idDetalleUno).stream()
                .filter(fila -> "CANCELADA".equals(fila.get("CODIGO_ESTADO"))).count();
        long pendientes = fixtura.tareas(idDetalleUno).stream()
                .filter(fila -> "PENDIENTE".equals(fila.get("CODIGO_ESTADO"))).count();
        assertThat(canceladas).isEqualTo(14);
        assertThat(pendientes).isEqualTo(6 + 14);

        StringBuilder tabla = new StringBuilder("\n=== Viajes a la BD por operación ===\n")
                .append(String.format("%-52s %10s %8s %10s %8s%n", "Operación", "Sentencias", "Commits",
                        "Lecturas+", "Total"));
        mediciones.forEach((nombre, m) -> tabla.append(String.format("%-52s %10d %8d %10d %8d%n", nombre,
                m.sentencias(), m.commits(), m.lecturasAdicionales(), m.total())));
        System.out.println(tabla);

        // Topes: los viajes medidos tras la optimización de 2026-12 (antes: 101, 16, 16, 12 y 202). Si un
        // cambio los supera, en producción cuesta ~230 ms por viaje extra: revisarlo antes de subir el tope.
        Map<String, Integer> topes = Map.of(
                "Generación sin nada que crear (ejecutar del grupo)", 17,
                "POST tareas/{id}/estado (COMPLETADA)", 10,
                "PUT tareas/{id}/asignacion (reasignar)", 12,
                "POST alertas/{id}/cierre", 10,
                "PUT planes/{p}/detalles/{d} (cambia horario)", 27);
        mediciones.forEach((nombre, m) -> assertThat(m.total())
                .as("viajes a la BD de «%s»", nombre)
                .isLessThanOrEqualTo(topes.get(nombre)));
    }

    private Medicion medir(Supplier<Object> operacion) {
        CONTADOR.reiniciar();
        if (Boolean.getBoolean("conteo.detalle")) {
            System.out.println("[conteo] ---------- operación ----------");
        }
        operacion.get();
        return CONTADOR.medicion();
    }

    /** Mismos datos con que la fixtura creó el detalle, salvo el horario. */
    private SolicitudGuardarDetalle solicitudCambioHorario(long idDetalle, String horario) {
        Map<String, Object> d = jdbcTemplate.queryForMap(
                "SELECT ID_MEDICAMENTO, ID_PRESENTACION, CONCENTRACION, INSTRUCCIONES, DOSIS_CANTIDAD, "
                        + "ID_UNIDAD_DOSIS, FECHA_INICIO, MODO_CALCULO_TERMINO, ID_RESPONSABLE_PREDETERMINADO "
                        + "FROM DETALLE_PLAN WHERE ID_DETALLE_PLAN = ?",
                idDetalle);
        List<Long> dias = jdbcTemplate.queryForList(
                "SELECT ID_DIA_SEMANA FROM DETALLE_PLAN_DIA WHERE ID_DETALLE_PLAN = ?", Long.class, idDetalle);
        return new SolicitudGuardarDetalle(numero(d.get("ID_MEDICAMENTO")), numero(d.get("ID_PRESENTACION")),
                (String) d.get("CONCENTRACION"), (String) d.get("INSTRUCCIONES"),
                (BigDecimal) d.get("DOSIS_CANTIDAD"), numero(d.get("ID_UNIDAD_DOSIS")), dias,
                JSON.readTree(horario), HOY, null, null, null,
                d.get("MODO_CALCULO_TERMINO") == null ? "AUTOMATICO" : (String) d.get("MODO_CALCULO_TERMINO"),
                null, numero(d.get("ID_RESPONSABLE_PREDETERMINADO")));
    }

    private static Long numero(Object valor) {
        return valor == null ? null : ((Number) valor).longValue();
    }

    private void autenticar(String uid) {
        Jwt jwt = Jwt.withTokenValue("token-de-prueba")
                .header("alg", "RS256")
                .subject(uid)
                .claim("email", uid + "@ejemplo.cl")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    record Medicion(int sentencias, int commits, int lecturasAdicionales) {
        int total() {
            return sentencias + commits + lecturasAdicionales;
        }
    }

    /**
     * Cuenta sentencias (un lote cuenta una vez), commits/rollbacks y
     * lecturas adicionales de filas: la primera lectura viaja con la
     * ejecución; cada {@code fetchSize} filas más es otro viaje, y si el
     * resultado termina justo en un múltiplo de {@code fetchSize}, detectar
     * el fin cuesta uno más.
     */
    static final class Contador implements QueryExecutionListener, MethodExecutionListener {

        /** {@code -Dconteo.detalle=true} imprime cada sentencia (para analizar, no para la suite). */
        private static final boolean DETALLE = Boolean.getBoolean("conteo.detalle");

        private final AtomicInteger sentencias = new AtomicInteger();
        private final AtomicInteger commits = new AtomicInteger();
        private final AtomicInteger lecturas = new AtomicInteger();
        private final Map<ResultSet, Integer> filasPorResultado = new IdentityHashMap<>();

        synchronized void reiniciar() {
            sentencias.set(0);
            commits.set(0);
            lecturas.set(0);
            filasPorResultado.clear();
        }

        synchronized Medicion medicion() {
            return new Medicion(sentencias.get(), commits.get(), lecturas.get());
        }

        @Override
        public void beforeQuery(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
        }

        @Override
        public void afterQuery(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
            sentencias.incrementAndGet();
            if (DETALLE) {
                String sql = queryInfoList.isEmpty() ? "?" : queryInfoList.get(0).getQuery();
                System.out.println("[conteo] " + (execInfo.isBatch() ? "LOTE(" + execInfo.getBatchSize() + ") " : "")
                        + sql.substring(0, Math.min(sql.length(), 160)));
            }
        }

        @Override
        public void beforeMethod(MethodExecutionContext contexto) {
        }

        @Override
        public synchronized void afterMethod(MethodExecutionContext contexto) {
            String metodo = contexto.getMethod().getName();
            Object objetivo = contexto.getTarget();
            if (objetivo instanceof Connection && ("commit".equals(metodo) || "rollback".equals(metodo))) {
                commits.incrementAndGet();
                if (DETALLE) {
                    System.out.println("[conteo] " + metodo.toUpperCase());
                }
                return;
            }
            if (objetivo instanceof ResultSet resultado && "next".equals(metodo)
                    && contexto.getResult() instanceof Boolean hayFila) {
                int tamanoLectura = tamanoLectura(resultado);
                int filas = filasPorResultado.getOrDefault(resultado, 0);
                if (hayFila) {
                    filas++;
                    filasPorResultado.put(resultado, filas);
                    if (filas > tamanoLectura && (filas - 1) % tamanoLectura == 0) {
                        lecturas.incrementAndGet();
                    }
                } else if (filas > 0 && filas % tamanoLectura == 0) {
                    lecturas.incrementAndGet();
                    filasPorResultado.put(resultado, -1);
                }
            }
        }

        private static int tamanoLectura(ResultSet resultado) {
            try {
                int tamano = resultado.getFetchSize();
                return tamano > 0 ? tamano : 10;
            } catch (SQLException ex) {
                return 10;
            }
        }
    }
}
