package io.github.batnam.loyalty.core.member;

import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.member.CustomerIdentityStore.Identity;
import io.github.batnam.loyalty.core.config.BankDeployment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CustomerIdentities {
    private final CustomerIdentityStore store;
    private final String source;
    private final String format;

    public CustomerIdentities(CustomerIdentityStore store, BankDeployment bank) {
        this.store = store;
        if (!store.bindDeployment(bank)) {
            throw new IllegalStateException("Bank identity, calendar or program does not match this deployment");
        }
        this.source = bank.identity() == null ? "" : bank.identity().source();
        this.format = bank.identity() == null ? "" : bank.identity().format();
    }

    @Transactional
    public Identity resolve(String namespace, String externalId, boolean create) {
        validate(namespace, externalId);
        var previous = store.find(namespace, externalId);
        if (previous.isPresent()) return previous.get();
        if (!create) throw missing();
        Long cif = null;
        if (namespace.equals("CIF") && externalId.matches("0|[1-9][0-9]{0,18}")) {
            try {
                cif = Long.valueOf(externalId);
            } catch (NumberFormatException outsideV1) {
                // The identifier is valid text even when it lies outside the v1 long range.
            }
        }
        store.register(namespace, externalId, cif);
        return store.find(namespace, externalId).orElseThrow(() ->
                CoreException.conflict("IDENTITY_CONFLICT", "customer key already assigned"));
    }

    public Identity reverse(long customerId) {
        return store.reverse(customerId).orElseThrow(CustomerIdentities::missing);
    }

    public void lockForEnrollment(long customerId) {
        if (customerId >= 0) {
            if (!source.isBlank() && !source.equals("CIF")) {
                throw CoreException.conflict("IDENTITY_SOURCE_MISMATCH", "numeric CIF enrollment is disabled");
            }
            store.register("CIF", Long.toString(customerId), customerId);
        }
        if (!store.lock(customerId)) throw missing();
    }

    public void requireVerified(long customer) {
        if (store.awaitingVerification(customer))
            throw CoreException.conflict("REVERIFICATION_REQUIRED","verify the closed account before opting in");
    }

    public void recordVerification(long customer, String receipt, java.time.Instant at) {
        if (receipt == null || receipt.isBlank() || receipt.length() > 128 || at == null || at.isAfter(java.time.Instant.now()))
            throw CoreException.badRequest("INVALID_VERIFICATION","dated verification receipt required");
        if (!store.lock(customer)) throw missing();
        if (!store.recordVerification(customer,receipt,at))
            throw CoreException.conflict("RECEIPT_CONFLICT","verification receipt already used");
    }

    private void validate(String namespace, String externalId) {
        if (namespace == null || !namespace.matches("[A-Z][A-Z0-9_]{0,31}")
                || externalId == null || externalId.isBlank() || externalId.length() > 128
                || !externalId.equals(externalId.strip()) || externalId.chars().anyMatch(Character::isISOControl)) {
            throw CoreException.badRequest("INVALID_IDENTITY", "invalid source or external identifier");
        }
        if (!source.isBlank() && !source.equals(namespace)) {
            throw CoreException.conflict("IDENTITY_SOURCE_MISMATCH", "unexpected identity source");
        }
        boolean valid = switch (format) {
            case "CIF" -> externalId.matches("[0-9]+");
            case "UUID" -> externalId.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
            case "TEXT", "" -> true;
            default -> false;
        };
        if (!valid) throw CoreException.badRequest("INVALID_IDENTITY", "identifier does not match the bank profile");
    }

    private static CoreException missing() {
        return CoreException.notFound("IDENTITY_NOT_FOUND", "unknown customer identity");
    }
}
