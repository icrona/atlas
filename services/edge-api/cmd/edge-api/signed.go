package main

import (
	"context"
	"crypto/ed25519"
	"fmt"
	"log/slog"
	"time"

	awsconfig "github.com/aws/aws-sdk-go-v2/config"
	awskms "github.com/aws/aws-sdk-go-v2/service/kms"
	"github.com/aws/aws-sdk-go-v2/service/secretsmanager"

	httpadapter "github.com/icrona/atlas/services/edge-api/internal/adapter/http"
	"github.com/icrona/atlas/services/edge-api/internal/adapter/kms"
	"github.com/icrona/atlas/services/edge-api/internal/adapter/postgres"
	"github.com/icrona/atlas/services/edge-api/internal/adapter/secrets"
	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/config"
)

// secretsTimeout bounds the reading of the secrets at start. A start that fails is tried again by the restart policy.
const secretsTimeout = 10 * time.Second

// signedTraffic is what the store setting switches on.
type signedTraffic struct {
	tokenKey ed25519.PrivateKey
	guards   httpadapter.Guards
	// ready is nil without a store.
	ready func(context.Context) error
	close func()
}

// openSigned wires the store and the two signature checks, or nothing when no database is set. The AWS client takes
// its region, endpoint and credentials from the standard AWS_* variables.
func openSigned(ctx context.Context, cfg config.Config, logger *slog.Logger) (signedTraffic, error) {
	off := signedTraffic{tokenKey: cfg.TokenKey, close: func() {}}
	if cfg.Store == nil {
		return off, nil
	}
	read, cancel := context.WithTimeout(ctx, secretsTimeout)
	defer cancel()
	aws, err := awsconfig.LoadDefaultConfig(read)
	if err != nil {
		return off, fmt.Errorf("AWS configuration: %w", err)
	}
	reader := secrets.New(secretsmanager.NewFromConfig(aws))

	written, err := reader.Text(read, cfg.Store.TokenSecretID)
	if err != nil {
		return off, err
	}
	tokenKey, err := config.TokenKey(written, cfg.Profile)
	if err != nil {
		return off, fmt.Errorf("the secret %s %w", cfg.Store.TokenSecretID, err)
	}
	written, err = reader.Text(read, cfg.Store.BankSecretID)
	if err != nil {
		return off, err
	}
	bankSecret, err := config.BankSecret(written, cfg.Profile)
	if err != nil {
		return off, fmt.Errorf("the secret %s %w", cfg.Store.BankSecretID, err)
	}

	store, err := postgres.Open(ctx, cfg.Store.URL, cfg.Store.User, cfg.Store.Password, cfg.Store.PoolSize)
	if err != nil {
		return off, err
	}
	box := kms.New(awskms.NewFromConfig(aws), cfg.Store.KMSKeyID)
	return signedTraffic{
		tokenKey: tokenKey,
		guards: httpadapter.Guards{
			Marketplace: httpadapter.MarketplaceGuard(app.NewAuthenticator(store, box, time.Now, logger), logger),
			Bank:        httpadapter.BankGuard(app.NewBankSignature(bankSecret, time.Now), logger),
		},
		ready: store.Ready,
		close: store.Close,
	}, nil
}
