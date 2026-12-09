package cl.adndigital.mejorvejez.tareas;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import cl.adndigital.mejorvejez.comun.ZonaNegocio;
import cl.adndigital.mejorvejez.tareas.FixturaGeneracion.Detalle;
import cl.adndigital.mejorvejez.tareas.FixturaGeneracion.Escenario;

/**
 * Regresión: una lectura hecha justo después de una escritura confirmada
 * debe ver el dato nuevo (en producción se reportó que, tras reasignar o
 * cambiar el estado de una tarea, el GET siguiente a veces devolvía el dato
 * anterior). Repite escribir → leer varias veces para pasar por todas las
 * conexiones del pool, alternando lecturas {@code readOnly} y escrituras.
 */
@SpringBootTest
@Import(ConfiguracionTestcontainers.class)
class LecturaTrasEscrituraTest {

    /** Lunes. */
    private static final LocalDate HOY = LocalDate.of(2026, 12, 7);

    @TestConfiguration(proxyBeanMethods = false)
    static class RelojFijo {
        @Bean
        @Primary
        Clock relojFijoDePrueba() {
            return Clock.fixed(HOY.atTime(7, 0).atZone(ZonaNegocio.ZONA).toInstant(), ZonaNegocio.ZONA);
        }
    }

    @Autowired
    private ServicioGeneracionTareas servicioGeneracion;

    @Autowired
    private ServicioEstadoTareas servicioEstado;

    @Autowired
    private ServicioAsignacionTareas servicioAsignacion;

    @Autowired
    private ServicioConsultaTareas servicioConsulta;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void limpiarContexto() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void reasignarYCambiarEstadoSeVenEnLaLecturaSiguiente() {
        FixturaGeneracion fixtura = new FixturaGeneracion(jdbcTemplate);
        Escenario e = fixtura.escenario(HOY, null);
        long idUno = fixtura.crearResponsable(e.idGrupo(), "ACTIVO");
        long idDos = fixtura.crearResponsable(e.idGrupo(), "ACTIVO");
        Detalle datos = new Detalle(HOY);
        datos.horas = List.of(LocalTime.of(8, 0), LocalTime.of(20, 0));
        datos.idResponsable = idUno;
        long idDetalle = fixtura.crearDetalle(e, datos);
        OffsetDateTime inicio = ZonedDateTime.of(HOY, LocalTime.MIDNIGHT, ZonaNegocio.ZONA).toOffsetDateTime();
        servicioGeneracion.ejecutar(inicio, inicio.plusDays(7), e.idGrupo());
        List<Long> tareas = fixtura.tareas(idDetalle).stream()
                .map(fila -> ((Number) fila.get("ID_TAREA")).longValue()).toList();
        long idCompletada = fixtura.idEstado("TAREA_CUIDADO", "COMPLETADA");
        FiltroTareas semana = new FiltroTareas(HOY, HOY.plusDays(6), null, null, false);

        autenticar(e.uidCoordinador());
        for (long idTarea : tareas.subList(0, 6)) {
            // Lecturas previas (transacciones readOnly) para "ensuciar" las conexiones del pool.
            servicioConsulta.listar(e.idGrupo(), semana);
            servicioConsulta.obtener(e.idGrupo(), idTarea);

            // Dos reasignaciones seguidas: la lectura debe ver la última.
            servicioAsignacion.asignar(e.idGrupo(), idTarea, new SolicitudAsignarTarea(idDos, null));
            assertThat(servicioConsulta.obtener(e.idGrupo(), idTarea).tarea().responsable().idUsuario())
                    .isEqualTo(idDos);
            servicioAsignacion.asignar(e.idGrupo(), idTarea, new SolicitudAsignarTarea(idUno, null));
            assertThat(servicioConsulta.obtener(e.idGrupo(), idTarea).tarea().responsable().idUsuario())
                    .isEqualTo(idUno);

            // Cambio de estado: la agenda debe mostrar el estado nuevo.
            servicioEstado.cambiarEstado(e.idGrupo(), idTarea, new SolicitudCambiarEstadoTarea(idCompletada, "Ok"));
            assertThat(servicioConsulta.listar(e.idGrupo(), semana).stream()
                    .filter(t -> t.idTarea() == idTarea).findFirst().orElseThrow().idEstado())
                    .isEqualTo(idCompletada);
        }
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
}
