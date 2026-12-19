package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.audit.AuditLogWriter;
import io.github.batnam.loyalty.earning.error.EarningException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

@Service
public class BankModules {
    public enum Action { APPROVE, GRANT, RETIRE, REVOKE }
    public record Review(String id, int version, String digest, String reason) {}
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final ModuleRunner runner;
    private final AuditLogWriter audit;
    private final String key;
    private final String bank;

    public BankModules(JdbcTemplate db, ObjectMapper mapper, ModuleRunner runner, AuditLogWriter audit,
                       @Value("${bank.id:}") String bank, @Value("${bank.modules.key:}") String key) {
        this.db = db;
        this.mapper = mapper;
        this.runner = runner;
        this.audit = audit;
        this.bank = bank;
        this.key = key;
    }

    public void authorize(String provided) {
        if (key.isBlank() || bank.isBlank() || !MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8))) throw forbidden();
    }

    private static EarningException forbidden() {
        return new EarningException(HttpStatus.FORBIDDEN, "MODULE_FORBIDDEN", "module or action not authorized for this program");
    }

    private static EarningException conflict() {
        return EarningException.conflict("MODULE_CONFLICT", "verify package version, digest and current state");
    }

    private JsonNode read(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("invalid stored module", ex);
        }
    }

    public List<Policy.ModuleRef> catalog(long program) {
        return db.query("""
            select id, version, digest from module_access join bank_module using(bank,digest)
             where bank=? and program_id=? and state='GRANTED' order by id,version
            """, (r,n) -> new Policy.ModuleRef(r.getString(1),r.getInt(2),r.getString(3)), bank,program);
    }

    public List<Map<String,Object>> inspect(long program) {
        return details(program, null);
    }

    private List<Map<String,Object>> details(long program, String digest) {
        return db.query("""
            select jsonb_build_object('package',package,'tested',tested,'program',program_id,'maker',maker,
              'checker',checker,'state',state,'history',history,
              'rules',(select coalesce(jsonb_agg(r.rule_id),'[]') from earning_rule r
                 where r.program_id=a.program_id and r.dsl_json->'module'->>'digest'=a.digest),
              'pending',w.total,'warnings',w.alerts)::text
              from module_access a join bank_module using(bank,digest)
              cross join lateral (
                select count(*) as total, coalesce(jsonb_agg(jsonb_build_object(
                  'rule',d.rule_id,'event',d.event_id,'groups',d.result->'waiting',
                  'reason',case when d.facts->'_module.evidence'->>'blockedReason' is not null then d.facts->'_module.evidence'->>'blockedReason'
                                 when d.facts->'_module.evidence'->>'group' is null then d.facts->'_module.evidence'->>'reason' else d.state end,
                  'review',coalesce(d.facts->'_module.evidence'->'review','false'),
                  'seconds',greatest(0,extract(epoch from now()-l.received_at))::bigint) order by l.received_at),'[]') as alerts
                from policy_decision d join earn_event_log l using(event_id)
                where d.program_id=a.program_id and d.facts->'_module.evidence'->>'digest'=a.digest
                  and d.state in ('WAITING_FACTS','WAITING_CLOSE')
              ) w
             where bank=? and program_id=? and (?::text is null or digest=?) order by id,version
            """, (r,n) -> mapper.convertValue(read(r.getString(1)), new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {}), bank,program,digest,digest);
    }

    @Transactional
    public Map<String,Object> register(long program, String actor, Object body) {
        JsonNode pkg = mapper.valueToTree(body);
        var a = pkg.path("artifact");
        if (!bank.equals(a.path("bank").asText()) || !actor.equals(a.path("author").asText())) throw forbidden();
        String digest = pkg.path("digest").asText();
        String id = a.path("id").asText();
        int version = a.path("version").asInt();
        var existing = db.queryForList("select digest from bank_module where bank=? and id=? and version=?",
                String.class, bank,id,version);
        if (!existing.isEmpty() && !existing.contains(digest)) throw conflict();
        if (existing.contains(digest)) {
            var prior = details(program,digest);
            if (!prior.isEmpty()) {
                if (!mapper.valueToTree(prior.getFirst().get("package")).equals(pkg)) throw conflict();
                return prior.getFirst();
            }
        }
        int tested = runner.inspect(pkg);
        db.update("""
                insert into bank_module(bank,id,version,digest,package,maker,tested)
                values(?,?,?,?,?::jsonb,?,?) on conflict do nothing
                """,bank,id,version,digest,pkg.toString(),actor,tested);
        int saved = db.update("""
                insert into module_access(bank,digest,program_id,history,state)
                select bank,digest,?,jsonb_build_array(jsonb_build_object('by',maker,'action','SUBMIT','at',now())),'SUBMITTED'
                  from bank_module where bank=? and id=? and version=? and digest=? and package=?::jsonb
                on conflict do nothing
                """,program,bank,id,version,digest,pkg.toString());
        var result = details(program,digest);
        if (result.isEmpty()) throw conflict();
        if (saved == 1) audit.record(actor, "ModuleSubmitted", "bank_module", digest, null,
                mapper.valueToTree(Map.of("program",program,"tested",tested)).toString());
        return result.getFirst();
    }

    // Called after a failed write has rolled back. Never persist the rejected body or its free text.
    @Transactional
    public void blocked(long program, String actor, String operation, String digest, String code) {
        audit.record(actor, "ModuleBlocked", "bank_module", digest, null,
                mapper.valueToTree(Map.of("program",program,"operation",operation,"reason",code)).toString());
    }

    @Transactional
    public Map<String,Object> review(long program, String actor, Action action, Review command) {
        var ref = new Policy.ModuleRef(command.id(), command.version(), command.digest());
        if (command.reason() == null || !command.reason().matches("[A-Z][A-Z0-9_]{1,63}"))
            throw new IllegalArgumentException("reason code required");
        var rows = db.queryForList("""
                select maker,state from module_access a join bank_module using(bank,digest)
                where bank=? and program_id=? and id=? and version=? and digest=? for update of a
                """, bank,program,ref.id(),ref.version(),ref.digest());
        if (rows.isEmpty()) throw conflict();
        if (actor.equals(rows.getFirst().get("maker")) && (action == Action.APPROVE || action == Action.GRANT))
            throw forbidden();
        String before = (String) rows.getFirst().get("state");
        String after = switch (action) {
            case APPROVE -> "SUBMITTED".equals(before) ? "APPROVED" : null;
            case GRANT -> "APPROVED".equals(before) ? "GRANTED" : null;
            case RETIRE -> "GRANTED".equals(before) ? "RETIRED" : null;
            case REVOKE -> !"REVOKED".equals(before) ? "REVOKED" : null;
        };
        if (after == null) throw conflict();
        db.update("""
                update module_access set state=?, checker=coalesce(?,checker),
                  history=history || jsonb_build_object('by',?::text,'action',?::text,'at',now(),'reason',?::text)
                 where bank=? and program_id=? and digest=?
                """, after,action == Action.APPROVE ? actor : null,actor,action.name(),command.reason(),bank,program,ref.digest());
        audit.record(actor, "Module" + action, "bank_module", ref.digest(), before,
                mapper.valueToTree(Map.of("program",program,"state",after,"reason",command.reason())).toString());
        return details(program,ref.digest()).getFirst();
    }

    // A revoke waits for in-flight evaluations. Retired packages can only finish existing rules.
    private JsonNode allowed(long program, Policy.ModuleRef ref, boolean existing) {
        if (key.isBlank()) throw forbidden();
        return db.query("""
                select package::text from module_access a join bank_module using(bank,digest)
                 where bank=? and program_id=? and id=? and version=? and digest=?
                   and (state='GRANTED' or (? and state='RETIRED')) for share of a
                """, (r,n) -> read(r.getString(1)),bank,program,ref.id(),ref.version(),ref.digest(),existing)
                .stream().findFirst().orElseThrow(BankModules::forbidden);
    }

    public void check(long program, Policy policy) {
        if (policy.module() != null) allowed(program, policy.module(), false);
    }

    void populate(long program, Policy.ModuleRef ref, Map<String,Object> facts) {
        // Only a saved decision can supply this evidence. Never trust a caller's classification.
        var previous = facts.get("_module.evidence");
        if (previous instanceof Map<?,?> saved && ref.digest().equals(saved.get("digest"))
                && Boolean.TRUE.equals(saved.get("review"))) return;
        try {
            var pkg = allowed(program, ref, true);
            if (previous instanceof Map<?,?> saved && ref.digest().equals(saved.get("digest"))
                    && saved.get("group") != null) return;
            var result = runner.classify(ref, pkg, facts.get("mcc"));
            facts.put("moduleGroup", result.group());
            facts.put("_module.evidence", result);
        } catch (EarningException blocked) {
            facts.remove("moduleGroup");
            var hold = mapper.createObjectNode();
            if (previous instanceof Map<?,?> saved && ref.digest().equals(saved.get("digest"))
                    && saved.get("group") != null) {
                hold = mapper.valueToTree(saved);
            } else {
                hold.put("id", ref.id()).put("version", ref.version()).put("digest", ref.digest());
                hold.put("reason", blocked.code());
            }
            hold.put("blockedReason", blocked.code()).put("review", !"MODULE_UNAVAILABLE".equals(blocked.code()));
            facts.put("_module.evidence", hold);
        }
    }

    ModuleRunner.Evidence classify(long program, Policy.ModuleRef ref, Object mcc) {
        return runner.classify(ref, allowed(program, ref, false), mcc);
    }
}
