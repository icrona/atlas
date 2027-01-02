package dev.atlas.ledger.domain;

import java.util.Arrays;

/** The part of the entry key before the first colon, and whether it records or corrects a bank movement. */
public enum EntryKind {
    PAYIN("payin", Classification.RECORDING),
    UNMATCHED("unmatched", Classification.RECORDING),
    PAYOUT_SETTLE("payout-settle", Classification.RECORDING),
    REFUND_SETTLE("refund-settle", Classification.RECORDING),
    PAYOUT_LATE_SETTLE("payout-late-settle", Classification.RECORDING),
    REFUND_LATE_SETTLE("refund-late-settle", Classification.RECORDING),
    UNMATCHED_DEBIT("unmatched-debit", Classification.RECORDING),
    CREDIT_RESTORE("credit-restore", Classification.RECORDING),
    DEBIT_RESTORE("debit-restore", Classification.RECORDING),
    PAYIN_REVERSE("payin-reverse", Classification.CORRECTION),
    SETTLE_REVERSE("settle-reverse", Classification.CORRECTION),
    RECON_WRITEOFF("recon-writeoff", Classification.CORRECTION),
    SUSPENSE_ASSIGN("suspense-assign", Classification.INTERNAL),
    RELEASE("release", Classification.INTERNAL),
    REFUND_RESERVE("refund-reserve", Classification.INTERNAL),
    REFUND_RETURN("refund-return", Classification.INTERNAL),
    PAYOUT_RESERVE("payout-reserve", Classification.INTERNAL),
    PAYOUT_RETURN("payout-return", Classification.INTERNAL);

    public enum Classification {
        /** The bank moved money. Accepted only when the net of the bank reference is zero. */
        RECORDING,
        /** Undoes or adjusts a recording. Accepted only when the net is the one it expects. */
        CORRECTION,
        /** Moves money inside the ledger. Never touches {@code BANK_SAFEGUARDING}. */
        INTERNAL
    }

    private final String code;
    private final Classification classification;

    EntryKind(String code, Classification classification) {
        this.code = code;
        this.classification = classification;
    }

    public String code() {
        return code;
    }

    public Classification classification() {
        return classification;
    }

    /** Undoes one earlier entry in full. A write-off is a correction but not a reversal. */
    public boolean isReversal() {
        return this == PAYIN_REVERSE || this == SETTLE_REVERSE;
    }

    public static EntryKind of(String code) {
        return Arrays.stream(values())
                .filter(kind -> kind.code.equals(code))
                .findFirst()
                .orElseThrow(() -> new InvalidEntryException("Unknown entry kind"));
    }
}
