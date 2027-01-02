package domain

// MarketplaceState is the state of a marketplace (domain model, tenancy and access).
type MarketplaceState string

// The states of a marketplace.
const (
	MarketplacePending   MarketplaceState = "PENDING"
	MarketplaceActive    MarketplaceState = "ACTIVE"
	MarketplaceSuspended MarketplaceState = "SUSPENDED"
)

// KeyState is the state of an API key.
type KeyState string

// The states of an API key. A revoked key stays, so that the audit trail can name it.
const (
	KeyActive  KeyState = "ACTIVE"
	KeyRevoked KeyState = "REVOKED"
)
