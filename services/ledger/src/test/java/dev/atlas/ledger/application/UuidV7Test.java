package dev.atlas.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Random;
import org.junit.jupiter.api.Test;

class UuidV7Test {

    private final UuidV7 ids = new UuidV7(new Random(1));

    @Test
    void anIdCarriesItsMillisecondTheVersionAndTheVariant() {
        var instant = Instant.parse("2027-01-02T03:04:05.678Z");

        var id = ids.at(instant);

        assertThat(id.getMostSignificantBits() >>> 16).isEqualTo(instant.toEpochMilli());
        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2);
    }

    @Test
    void idsOfLaterMicrosecondsSortLaterWithinOneMillisecondToo() {
        var start = Instant.parse("2027-01-02T03:04:05.678Z");
        var made = new ArrayList<String>();

        // A whole millisecond and into the next, one microsecond apart.
        for (int micro = 0; micro <= 1_100; micro++) {
            made.add(ids.at(start.plusNanos(micro * 1_000L)).toString());
        }

        assertThat(made).isSorted().doesNotHaveDuplicates();
    }
}
