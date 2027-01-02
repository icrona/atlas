package checker

import (
	"slices"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protowire"
)

func TestEntryIDOfAnEvent(t *testing.T) {
	const id = "0192f0e0-0000-7000-8000-000000000001"
	entry := protowire.AppendString(protowire.AppendTag(nil, entryID, protowire.BytesType), id)
	// A field before the wanted one, and a number of another kind, are skipped.
	event := protowire.AppendString(protowire.AppendTag(nil, 1, protowire.BytesType), "event")
	event = protowire.AppendVarint(protowire.AppendTag(event, 3, protowire.VarintType), 1)
	event = protowire.AppendBytes(protowire.AppendTag(event, eventEntry, protowire.BytesType), entry)

	got, err := entryIDOf(event)

	if err != nil || got.String() != id {
		t.Errorf("%s, %v", got, err)
	}
	for name, bad := range map[string][]byte{"empty": nil, "cut": event[:len(event)-1], "noise": {0xff}} {
		if _, err := entryIDOf(bad); err == nil {
			t.Errorf("%s was read", name)
		}
	}
}

func TestChangesOfClosedMonths(t *testing.T) {
	through := time.Date(2026, 3, 1, 0, 0, 0, 0, time.UTC)
	last := history{Through: through, Partitions: map[string]partitionState{
		"postings_y2026m01": {2, "a"},
		"postings_y2026m02": {2, "b"},
	}}
	now := history{Partitions: map[string]partitionState{
		// February is gone. December was empty and is not any more. March has closed since the last run.
		"postings_y2025m12": {1, "c"},
		"postings_y2026m01": {2, "a"},
		"postings_y2026m03": {1, "d"},
	}}

	var named []string
	for _, row := range changes(last, now) {
		named = append(named, row["partition"]+": "+row["problem"])
	}

	want := []string{
		"postings_y2025m12: rows appeared in a month that was empty",
		"postings_y2026m02: rows were added or removed",
	}
	if !slices.Equal(named, want) {
		t.Errorf("%v", named)
	}
	if first := changes(history{}, now); len(first) != 0 {
		t.Errorf("a first run found %v", first)
	}
}

func TestFirstUUIDOfAMonth(t *testing.T) {
	got := firstUUIDOf(time.UnixMilli(0x0192f0e0abcd)).String()

	if got != "0192f0e0-abcd-0000-0000-000000000000" {
		t.Error(got)
	}
}
