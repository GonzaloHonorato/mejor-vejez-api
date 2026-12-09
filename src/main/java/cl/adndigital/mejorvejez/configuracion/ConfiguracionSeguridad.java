package cl.adndigital.mejorvejez.configuracion;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfigurationSource;

import cl.adndigital.mejorvejez.comun.ClaveServicio;
import cl.adndigital.mejorvejez.seguridad.ManejadorErroresSeguridad;

import tools.jackson.databind.json.JsonMapper;

/**
 * API stateless: cada request trae el ID token de Firebase en
 * {@code Authorization: Bearer <token>} y se valida como JWT (ver
 * application.properties). Todo lo que no sea público exige token.
 *
 * <p>{@link ManejadorErroresSeguridad} se registra dos veces porque cubre
 * dos puntos distintos de la cadena: {@code exceptionHandling} atiende el
 * caso sin token (no hay ningún intento de autenticación, así que el
 * {@code AuthenticationEntryPoint} del resource server nunca se invoca) y
 * el acceso denegado (403); {@code oauth2ResourceServer} atiende el token
 * inválido (401), que el filtro del resource server resuelve antes y con
 * su propio {@code AuthenticationEntryPoint} si no se sobrescribe acá.
 *
 * <p>Fase 9: {@code /api/interno/**} (lo consumen los microservicios de
 * Alertas y Reportes) tiene su PROPIA cadena ({@link #cadenaInterna},
 * {@code @Order(1)}, así que se evalúa antes de esta) protegida solo por
 * {@link FiltroClaveServicio}: no configura {@code oauth2ResourceServer},
 * por lo que un JWT de usuario no abre esas rutas. La cadena de esta clase
 * pasa a {@code @Order(2)}.
 *
 * <p>{@link ClaveServicio} se construye directamente con el valor resuelto
 * por {@code @Value} en vez de inyectarse como bean: así ningún otro
 * contexto de prueba que solo importe esta clase (hay varios {@code
 * @WebMvcTest} que importan {@code ConfiguracionSeguridad} sin conocer
 * Fase 9) tiene que proveer un bean nuevo.
 */
@Configuration
@EnableWebSecurity
public class ConfiguracionSeguridad {

    @Bean
    @Order(1)
    public SecurityFilterChain cadenaInterna(HttpSecurity http,
            @Value("${mejorvejez.interno.clave-servicio}") String claveServicioConfigurada,
            JsonMapper jsonMapper) throws Exception {
        ClaveServicio claveServicio = new ClaveServicio(claveServicioConfigurada);
        http
            .securityMatcher("/api/interno/**")
            // CSRF desactivado a propósito (Sonar java:S4502, revisado): las rutas
            // internas las llaman solo los microservicios, con la cabecera de la
            // clave de servicio; no hay sesión ni cookies que un navegador pueda
            // enviar solo, así que no existe el ataque CSRF que el token evitaría.
            .csrf(csrf -> csrf.disable()) // NOSONAR java:S4502 justificado arriba
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
            .formLogin(form -> form.disable())
            .httpBasic(basic -> basic.disable())
            .addFilterBefore(new FiltroClaveServicio(claveServicio, jsonMapper),
                    UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   CorsConfigurationSource corsConfigurationSource,
                                                   ManejadorErroresSeguridad manejadorErroresSeguridad) throws Exception {
        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource))
            // CSRF desactivado a propósito (Sonar java:S4502, revisado): la API es
            // STATELESS y autentica SOLO con el JWT de Firebase en la cabecera
            // Authorization: Bearer (nunca con cookies ni sesión). El navegador no
            // adjunta esa cabecera por su cuenta en una petición de otro sitio, así
            // que no hay credencial ambiental que un ataque CSRF pueda aprovechar.
            // Si algún día se autentica con cookies, hay que reactivar CSRF.
            .csrf(csrf -> csrf.disable()) // NOSONAR java:S4502 justificado arriba
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/salud").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/publico/**").permitAll()
                .anyRequest().authenticated()
            )
            .exceptionHandling(exceptions -> exceptions
                .authenticationEntryPoint(manejadorErroresSeguridad)
                .accessDeniedHandler(manejadorErroresSeguridad)
            )
            .formLogin(form -> form.disable())
            .httpBasic(basic -> basic.disable())
            .oauth2ResourceServer(oauth2 -> oauth2
                .bearerTokenResolver(resolverDeTokenSinRutasPublicas())
                .authenticationEntryPoint(manejadorErroresSeguridad)
                .accessDeniedHandler(manejadorErroresSeguridad)
                .jwt(Customizer.withDefaults())
            );
        return http.build();
    }

    /**
     * Un {@code Authorization: Bearer <token>} inválido o vencido no debe
     * romper {@code /api/publico/**}: por omisión, el filtro del resource
     * server intenta autenticar CUALQUIER request que traiga esa cabecera,
     * sin importar si la ruta exige token, y un token inválido ahí dispara
     * un 401 antes de llegar a la decisión de {@code permitAll}. Para esas
     * rutas, este resolver devuelve {@code null} (como si no hubiera
     * token), así el filtro nunca intenta autenticar y la petición sigue
     * como anónima.
     */
    private static BearerTokenResolver resolverDeTokenSinRutasPublicas() {
        BearerTokenResolver resolverPorOmision = new DefaultBearerTokenResolver();
        RequestMatcher rutasPublicas = PathPatternRequestMatcher.pathPattern("/api/publico/**");
        return request -> rutasPublicas.matches(request) ? null : resolverPorOmision.resolve(request);
    }
}
