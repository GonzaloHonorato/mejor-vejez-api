package cl.adndigital.mejorvejez.grupos;

import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RepositorioGrupoFamiliar extends JpaRepository<GrupoFamiliar, Long> {

    /** Todos los grupos, ordenados por nombre ({@code GET /api/grupos?todos=true}, solo administrador). */
    List<GrupoFamiliar> findAllByOrderByNombreGrupoAsc();

    /**
     * Lee el grupo con {@code SELECT ... FOR UPDATE}: serializa las
     * operaciones que cambian integrantes o roles del mismo grupo (p.ej. la
     * salida del último coordinador). Debe llamarse dentro de una
     * transacción; el bloqueo dura hasta que esta termina.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM GrupoFamiliar g WHERE g.idGrupo = :idGrupo")
    Optional<GrupoFamiliar> bloquearPorId(@Param("idGrupo") long idGrupo);

    /**
     * El grupo y el nombre del rol de la membresía de {@code idUsuario} en
     * él si está en {@code idEstadoIntegrante} (normalmente {@code ACTIVO}):
     * una fila {@code [GrupoFamiliar, String]}, con el rol {@code null} si no
     * tiene esa membresía; ninguna fila si el grupo no existe. Una sola
     * consulta en vez de tres (grupo, integrante y rol): la usa {@code
     * seguridad.ServicioAutorizacion} en cada petición de un grupo, y en
     * producción cada viaje a la base cuesta ~230 ms. {@code
     * UQ_INTEGRANTE_GRUPO} (grupo, usuario) garantiza a lo sumo una membresía.
     */
    @Query("SELECT g, r.nombreRol FROM GrupoFamiliar g "
            + "LEFT JOIN IntegranteGrupo i ON i.idGrupo = g.idGrupo AND i.idUsuario = :idUsuario "
            + "AND i.idEstado = :idEstadoIntegrante "
            + "LEFT JOIN RolGrupo r ON r.idRol = i.idRol "
            + "WHERE g.idGrupo = :idGrupo")
    List<Object[]> buscarConRolDeUsuario(@Param("idGrupo") long idGrupo, @Param("idUsuario") long idUsuario,
            @Param("idEstadoIntegrante") long idEstadoIntegrante);
}
