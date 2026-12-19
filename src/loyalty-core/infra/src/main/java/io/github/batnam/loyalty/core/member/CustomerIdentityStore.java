package io.github.batnam.loyalty.core.member;

import io.github.batnam.loyalty.core.config.BankDeployment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;

@Repository
public class CustomerIdentityStore {
    private final JdbcTemplate jdbc;

    public CustomerIdentityStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Identity(long customerId, String source, String externalId) {}

    private static final RowMapper<Identity> IDENTITY = (rs, row) ->
            new Identity(rs.getLong("customer_id"), rs.getString("source"), rs.getString("external_id"));

    public Optional<Identity> find(String source, String externalId) {
        return jdbc.query("select * from customer_identity where source=? and external_id=?",
                IDENTITY, source, externalId).stream().findFirst();
    }

    public Optional<Identity> reverse(long id) {
        return jdbc.query("select * from customer_identity where customer_id=?", IDENTITY, id)
                .stream().findFirst();
    }

    public void register(String source, String externalId, Long numericCif) {
        jdbc.update("""
                insert into customer_identity(customer_id,source,external_id)
                values (coalesce(?,nextval('mapped_customer_id')),?,?) on conflict do nothing
                """, numericCif, source, externalId);
    }

    /** Lock the customer before looking for a possibly absent membership. */
    public boolean lock(long customerId) {
        return !jdbc.queryForList("select customer_id from customer_identity where customer_id=? for update",
                Long.class, customerId).isEmpty();
    }

    public boolean awaitingVerification(long customer) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select 1 from member m join membership_history h using(member_id)
                 where m.customer_id=? and m.status='CLOSED' and h.status='CLOSED'
                   and not exists(select 1 from identity_reverification v
                       where v.customer_id=m.customer_id and v.verified_at>=h.observed_at))
                """, Boolean.class, customer));
    }

    public boolean recordVerification(long customer, String ref, java.time.Instant at) {
        return jdbc.update("""
                insert into identity_reverification(customer_id,receipt,verified_at) values(?,?,?)
                on conflict(receipt) do update set receipt=excluded.receipt
                    where identity_reverification.customer_id=excluded.customer_id
                      and identity_reverification.verified_at=excluded.verified_at
                """, customer, ref, java.sql.Timestamp.from(at)) == 1;
    }

    /** A different profile cannot reuse this database, even across a process restart. */
    @Transactional
    public boolean bindDeployment(BankDeployment bank) {
        if (bank.id() == null) {
            return Boolean.TRUE.equals(jdbc.queryForObject("select not exists(select 1 from deployment_identity)",
                    Boolean.class));
        }
        var identity = bank.identity();
        if (identity == null || bank.id().isBlank() || identity.source() == null || identity.format() == null
                || bank.zone() == null || bank.programs() == null || bank.programs().isEmpty()) return false;
        LocalDate today = LocalDate.now(ZoneId.of(bank.zone()));
        for (var program : bank.programs()) {
            if (program.currency() == null || !program.currency().matches("VND|USD|THB")
                    || program.effectiveFrom() == null || program.effectiveFrom().isAfter(today)
                    || !Boolean.TRUE.equals(jdbc.queryForObject("""
                        select exists(select 1 from program where program_id=? and program_code=?)
                        """, Boolean.class, program.id(), program.code()))) return false;
        }
        String pattern = switch (identity.format()) {
            case "CIF" -> "^[0-9]+$";
            case "UUID" -> "^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$";
            case "TEXT" -> "^.+$";
            default -> null;
        };
        if (pattern == null || Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from customer_identity where source<>? or external_id !~ ?)",
                Boolean.class, identity.source(), pattern))) {
            return false;
        }
        jdbc.update("""
                insert into deployment_identity(bank_id,source,id_format,business_zone)
                values (?,?,?,?) on conflict (singleton) do update set business_zone=excluded.business_zone
                where deployment_identity.business_zone is null
                    and deployment_identity.bank_id=excluded.bank_id
                    and deployment_identity.source=excluded.source
                    and deployment_identity.id_format=excluded.id_format
                """, bank.id(), identity.source(), identity.format(), bank.zone());
        if (jdbc.queryForList("""
                select bank_id from deployment_identity
                where (bank_id,source,id_format,business_zone)=(?,?,?,?) for update
                """, String.class, bank.id(), identity.source(), identity.format(), bank.zone()).isEmpty()) return false;
        var pinned = jdbc.query("select * from deployment_program", (row, index) ->
                new BankDeployment.Program(row.getLong("program_id"), row.getString("program_code"),
                        row.getString("currency"), row.getObject("effective_from", LocalDate.class)));
        if (!pinned.isEmpty()) {
            return pinned.size() == bank.programs().size() && bank.programs().containsAll(pinned);
        }
        for (var program : bank.programs()) {
            jdbc.update("insert into deployment_program(program_id,program_code,currency,effective_from) values(?,?,?,?)",
                    program.id(), program.code(), program.currency(), program.effectiveFrom());
        }
        return true;
    }
}
