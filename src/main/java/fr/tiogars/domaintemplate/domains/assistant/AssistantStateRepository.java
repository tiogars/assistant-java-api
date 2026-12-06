package fr.tiogars.domaintemplate.domains.assistant;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface AssistantStateRepository extends JpaRepository<AssistantStateEntity, UUID> {
    /** ON CONFLICT makes simultaneous first reads safe, without an application-local lock. */
    @Modifying
    @Query(value = """
            INSERT INTO assistant_state (id, version, payload)
            VALUES ('00000000-0000-4000-8000-000000000001', 0, CAST(:payload AS jsonb))
            ON CONFLICT (id) DO NOTHING
            """, nativeQuery = true)
    void initialize(String payload);
}
