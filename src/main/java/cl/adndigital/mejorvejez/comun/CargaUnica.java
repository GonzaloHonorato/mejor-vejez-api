package cl.adndigital.mejorvejez.comun;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Un valor que se carga perezosamente en el primer uso y queda fijo, seguro
 * entre hilos. Pensado para cachés de catálogos que no cambian en caliente
 * (los siembra Flyway y cualquier cambio llega con un despliegue que reinicia
 * la aplicación).
 *
 * <p>El valor se publica con {@link AtomicReference#compareAndExchange}: si
 * dos hilos lo cargan a la vez, los dos terminan usando la MISMA instancia
 * (la del primero que la publica) y la otra se descarta. Por eso el cargador
 * debe ser idempotente y devolver un valor inmutable (p. ej. {@code
 * Map.copyOf} o {@code Collectors.toUnmodifiableMap}). Reemplaza al patrón
 * "campo {@code volatile} + asignación", que Sonar (java:S3077) marca porque
 * {@code volatile} solo publica la referencia, no protege el contenido.
 */
public final class CargaUnica<T> {

    private final AtomicReference<T> valor = new AtomicReference<>();
    private final Supplier<T> cargador;

    /** @param cargador idempotente; no debe devolver {@code null}. */
    public CargaUnica(Supplier<T> cargador) {
        this.cargador = Objects.requireNonNull(cargador, "cargador");
    }

    /** El valor cargado; lo carga en la primera llamada. */
    public T obtener() {
        T actual = valor.get();
        if (actual != null) {
            return actual;
        }
        T cargado = Objects.requireNonNull(cargador.get(), "El cargador devolvió null");
        T publicadoAntes = valor.compareAndExchange(null, cargado);
        return publicadoAntes != null ? publicadoAntes : cargado;
    }
}
