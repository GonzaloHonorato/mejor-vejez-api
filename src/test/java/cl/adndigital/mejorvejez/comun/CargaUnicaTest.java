package cl.adndigital.mejorvejez.comun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class CargaUnicaTest {

    @Test
    void cargaEnElPrimerUsoYLuegoReutilizaElValor() {
        AtomicInteger cargas = new AtomicInteger();
        CargaUnica<Map<Long, String>> carga = new CargaUnica<>(() -> {
            cargas.incrementAndGet();
            return Map.of(1L, "uno");
        });

        assertThat(cargas).hasValue(0);
        Map<Long, String> primera = carga.obtener();
        Map<Long, String> segunda = carga.obtener();

        assertThat(cargas).hasValue(1);
        assertThat(segunda).isSameAs(primera).containsEntry(1L, "uno");
    }

    @Test
    void hilosConcurrentesObtienenTodosLaMismaInstancia() throws Exception {
        int hilos = 16;
        CountDownLatch partida = new CountDownLatch(1);
        CargaUnica<Map<Long, String>> carga = new CargaUnica<>(() -> {
            esperar(partida);
            return Map.copyOf(Map.of(1L, "uno"));
        });
        ExecutorService ejecutor = Executors.newFixedThreadPool(hilos);
        try {
            List<Future<Map<Long, String>>> resultados = new ArrayList<>();
            for (int i = 0; i < hilos; i++) {
                resultados.add(ejecutor.submit(carga::obtener));
            }
            partida.countDown();
            Map<Long, String> esperado = carga.obtener();
            for (Future<Map<Long, String>> resultado : resultados) {
                assertThat(resultado.get()).isSameAs(esperado);
            }
        } finally {
            ejecutor.shutdownNow();
        }
    }

    @Test
    void cargadorQueDevuelveNullFallaConMensajeClaro() {
        CargaUnica<String> carga = new CargaUnica<>(() -> null);

        assertThatThrownBy(carga::obtener).isInstanceOf(NullPointerException.class)
                .hasMessageContaining("cargador");
    }

    private static void esperar(CountDownLatch partida) {
        try {
            partida.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
