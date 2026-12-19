package io.github.batnam.loyalty.earning.ledger;

/** The only field Earning consumes from each entry in Core's earn-event response. */
public record LedgerEntryResponse(long entryId) {}
