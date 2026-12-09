package cl.adndigital.mejorvejez;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class MejorVejezApiApplication {

	/**
	 * Propiedad de sistema de HikariCP: si una conexión se usó hace menos de
	 * este tiempo, Hikari la presta sin validarla ({@code isValid}, un viaje
	 * a la base). Por omisión son 500 ms, así que casi toda petición pagaba
	 * un viaje extra (~230 ms en producción, con la app y Oracle en
	 * continentes distintos). Con 15 s, las acciones seguidas de un usuario
	 * reutilizan la conexión sin validar; pasado ese tiempo se valida como
	 * siempre, y el keepalive de 60 s ({@code
	 * spring.datasource.hikari.keepalive-time}) sigue probando las ociosas en
	 * segundo plano. Riesgo acotado: una conexión que se cortó en los últimos
	 * 15 s haría fallar esa petición (Hikari la descarta y la siguiente usa
	 * otra). Se puede cambiar con {@code -Dcom.zaxxer.hikari.aliveBypassWindowMs}.
	 */
	static final String PROPIEDAD_VENTANA_SIN_VALIDAR = "com.zaxxer.hikari.aliveBypassWindowMs";
	static final String VENTANA_SIN_VALIDAR_MS = "15000";

	public static void main(String[] args) {
		// Debe fijarse antes de que se cargue HikariCP (la lee al iniciar la clase).
		if (System.getProperty(PROPIEDAD_VENTANA_SIN_VALIDAR) == null) {
			System.setProperty(PROPIEDAD_VENTANA_SIN_VALIDAR, VENTANA_SIN_VALIDAR_MS);
		}
		SpringApplication.run(MejorVejezApiApplication.class, args);
	}

}
