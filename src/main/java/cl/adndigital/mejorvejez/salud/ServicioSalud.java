package cl.adndigital.mejorvejez.salud;

import java.sql.Connection;

import javax.sql.DataSource;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

/**
 * Revisa si la base de datos responde y arma el cuerpo público de {@code
 * GET /api/salud} ({@link RespuestaSalud}). La latencia medida va solo al log
 * (nivel debug), nunca a la respuesta: el endpoint es público.
 */
@Slf4j
@Service
public class ServicioSalud {

    static final String DISPONIBLE = "DISPONIBLE";
    static final String NO_DISPONIBLE = "NO_DISPONIBLE";
    static final String DEGRADADO = "DEGRADADO";

    private final DataSource dataSource;

    public ServicioSalud(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public RespuestaSalud verificar() {
        String estadoBaseDatos = verificarBaseDatos();
        String estado = DISPONIBLE.equals(estadoBaseDatos) ? DISPONIBLE : DEGRADADO;
        return new RespuestaSalud(estado, new RespuestaSalud.Componente(estadoBaseDatos));
    }

    private String verificarBaseDatos() {
        long inicio = System.nanoTime();
        try (Connection connection = dataSource.getConnection()) {
            boolean valida = connection.isValid(2);
            log.debug("Salud: base de datos {} en {} ms", valida ? DISPONIBLE : NO_DISPONIBLE,
                    (System.nanoTime() - inicio) / 1_000_000);
            return valida ? DISPONIBLE : NO_DISPONIBLE;
        } catch (Exception e) {
            // El detalle va al log, no a la respuesta: el endpoint es público.
            log.warn("Salud: la base de datos no responde: {}", e.getMessage());
            return NO_DISPONIBLE;
        }
    }
}
