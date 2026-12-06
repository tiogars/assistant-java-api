package fr.tiogars.domaintemplate.domains.assistant;

import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/** One atomic document for the explicitly configured, single deployment account. */
@Entity
@Table(name = "assistant_state")
public class AssistantStateEntity {
    static final UUID ACCOUNT_ID = UUID.fromString("00000000-0000-4000-8000-000000000001");

    @Id
    private UUID id;

    @Version
    @Column(nullable = false)
    private long version;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private String payload;

    protected AssistantStateEntity() { }

    public long getVersion() {
        return version;
    }

    public String getPayload() {
        return payload;
    }

    public void replacePayload(String value) {
        payload = value;
    }
}
