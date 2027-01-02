// Package secrets reads what edge-api keeps in Secrets Manager: its signing key and the bank's secret.
package secrets

import (
	"context"
	"fmt"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/secretsmanager"
)

// API is what the adapter needs of Secrets Manager.
type API interface {
	GetSecretValue(context.Context, *secretsmanager.GetSecretValueInput, ...func(*secretsmanager.Options),
	) (*secretsmanager.GetSecretValueOutput, error)
}

// Reader reads secrets by name.
type Reader struct{ client API }

// New returns a reader.
func New(client API) Reader { return Reader{client: client} }

// Text returns the current value of a secret that holds a string. The error names the secret, never its value.
func (r Reader) Text(ctx context.Context, name string) (string, error) {
	out, err := r.client.GetSecretValue(ctx, &secretsmanager.GetSecretValueInput{SecretId: aws.String(name)})
	if err != nil {
		return "", fmt.Errorf("read the secret %s: %w", name, err)
	}
	value := aws.ToString(out.SecretString)
	if value == "" {
		return "", fmt.Errorf("the secret %s is empty", name)
	}
	return value, nil
}
