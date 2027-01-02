// Package domain holds the words edge-api speaks. It imports the standard library only.
package domain

// Money is a whole number of minor units in one currency.
type Money struct {
	AmountMinor int64
	// Currency is an ISO 4217 code, for example SGD.
	Currency string
}

// Account is a ledger account and its balance, as the ledger reports it.
type Account struct {
	ID      string
	Type    string
	Balance Money
}
