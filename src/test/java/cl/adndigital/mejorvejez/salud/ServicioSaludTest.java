package cl.adndigital.mejorvejez.salud;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

class ServicioSaludTest {

    @Test
    void baseDisponibleDaEstadoDisponible() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conexion = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(conexion);
        when(conexion.isValid(2)).thenReturn(true);

        RespuestaSalud respuesta = new ServicioSalud(dataSource).verificar();

        assertThat(respuesta.estado()).isEqualTo("DISPONIBLE");
        assertThat(respuesta.baseDatos().estado()).isEqualTo("DISPONIBLE");
    }

    @Test
    void conexionInvalidaDaEstadoDegradado() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conexion = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(conexion);
        when(conexion.isValid(2)).thenReturn(false);

        RespuestaSalud respuesta = new ServicioSalud(dataSource).verificar();

        assertThat(respuesta.estado()).isEqualTo("DEGRADADO");
        assertThat(respuesta.baseDatos().estado()).isEqualTo("NO_DISPONIBLE");
    }

    @Test
    void baseCaidaDaEstadoDegradadoSinPropagarElError() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("ORA-12541: sin listener en 10.0.0.5"));

        RespuestaSalud respuesta = new ServicioSalud(dataSource).verificar();

        assertThat(respuesta.estado()).isEqualTo("DEGRADADO");
        assertThat(respuesta.baseDatos().estado()).isEqualTo("NO_DISPONIBLE");
    }
}
