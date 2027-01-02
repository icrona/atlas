package dev.atlas.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EntryIdTest {

    // The step above a floor is one more than the last 32 bits of the candidate: here, one.
    private static final EntryId LOW = id("00000000-0001-7000-8000-000000000000");

    @Test
    void anIdAboveTheFloorStaysAsItIs() {
        var floor = id("019b0000-0000-7123-8000-000000000005");
        var candidate = id("019b0000-0000-7123-8000-000000000006");

        assertThat(candidate.above(Optional.of(floor))).isSameAs(candidate);
    }

    @Test
    void anIdWithNoFloorStaysAsItIs() {
        assertThat(LOW.above(Optional.empty())).isSameAs(LOW);
    }

    @Test
    void anIdEqualToTheFloorGoesAboveIt() {
        var floor = id("019b0000-0000-7123-8000-000100000000");

        assertThat(floor.above(Optional.of(floor))).isEqualTo(id("019b0000-0000-7123-8000-000100000001"));
    }

    @Test
    void anIdOneBitBelowTheFloorGoesAboveIt() {
        var floor = id("019b0000-0000-7123-8000-000100000001");
        var candidate = id("019b0000-0000-7123-8000-000100000000");

        assertThat(candidate.above(Optional.of(floor))).isEqualTo(id("019b0000-0000-7123-8000-000100000002"));
    }

    @Test
    void aFullRandBCarriesIntoRandA() {
        var floor = id("019b0000-0000-7123-bfff-ffffffffffff");

        assertThat(LOW.above(Optional.of(floor))).isEqualTo(id("019b0000-0000-7124-8000-000000000000"));
    }

    @Test
    void aFullRandACarriesIntoTheTime() {
        var floor = id("019b0000-ffff-7fff-bfff-ffffffffffff");

        assertThat(LOW.above(Optional.of(floor))).isEqualTo(id("019b0001-0000-7000-8000-000000000000"));
    }

    @Test
    void twoIdsWithOneFloorDoNotGetOneId() {
        var floor = Optional.of(id("019b0000-0000-7123-8000-000000000000"));

        var one = id("00000000-0001-7000-8000-000012345678").above(floor);
        var other = id("00000000-0001-7000-8000-00009abcdef0").above(floor);

        assertThat(one).isNotEqualTo(other);
    }

    @Test
    void theResultIsAVersion7IdStrictlyAboveTheFloor() {
        var random = new Random(1);
        for (int i = 0; i < 10_000; i++) {
            var floor = random(random);
            // Half of them with everything under the time set, so that the carries happen.
            if (i % 2 == 0) {
                floor = new EntryId(new UUID(floor.value().getMostSignificantBits() | 0x0FFF, 0xBFFF_FFFF_FFFF_FFFFL));
            }
            var candidate = i % 3 == 0 ? floor : random(random);

            var result = candidate.above(Optional.of(floor));

            assertThat(result).isGreaterThan(floor);
            assertThat(result.value().version()).isEqualTo(7);
            assertThat(result.value().variant()).isEqualTo(2);
            // The text of a UUID sorts as its unsigned bytes do.
            assertThat(result.toString()).isGreaterThan(floor.toString());
        }
    }

    @Test
    void theOrderIsUnsigned() {
        assertThat(id("f0000000-0000-7000-8000-000000000000"))
                .isGreaterThan(id("70000000-0000-7000-8000-000000000000"));
    }

    @Test
    void thereIsNoIdAboveTheLastOne() {
        var last = Optional.of(id("ffffffff-ffff-7fff-bfff-ffffffffffff"));

        assertThatThrownBy(() -> LOW.above(last)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFloorThatIsNotAVersion7IdIsAFault() {
        var other = Optional.of(id("019b0000-0000-4123-8000-000000000000"));

        assertThatThrownBy(() -> LOW.above(other)).isInstanceOf(IllegalStateException.class);
    }

    private static EntryId random(Random random) {
        // The top bit of the time stays clear, so that the time cannot run out.
        long high = (random.nextLong() >>> 1 & ~0xF000L) | 0x7000L;
        return new EntryId(new UUID(high, (random.nextLong() >>> 2) | Long.MIN_VALUE));
    }

    private static EntryId id(String text) {
        return EntryId.parse(text);
    }
}
