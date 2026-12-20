package ke.chamacore.audit

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID

data class AuditRecord(val at: OffsetDateTime, val actor: String, val action: String, val detail: String)

/** Append-only trail of who did what (the table refuses updates and deletes). */
@Component
class AuditLog(private val jdbc: JdbcClient, private val json: JsonMapper) {
    fun record(groupId: UUID?, actor: String, action: String, detail: Map<String, Any?> = emptyMap()) {
        jdbc.sql("insert into audit_log (group_id, actor, action, detail) values (:g, :actor, :action, cast(:detail as jsonb))")
            .param("g", groupId)
            .param("actor", actor)
            .param("action", action)
            .param("detail", json.writeValueAsString(detail))
            .update()
    }

    fun forGroup(groupId: UUID, limit: Int = 200): List<AuditRecord> =
        jdbc.sql("select created_at, actor, action, detail::text from audit_log where group_id = :g order by id desc limit :n")
            .param("g", groupId)
            .param("n", limit)
            .query { rs, _ -> AuditRecord(rs.getObject(1, OffsetDateTime::class.java), rs.getString(2), rs.getString(3), rs.getString(4)) }
            .list()
}
