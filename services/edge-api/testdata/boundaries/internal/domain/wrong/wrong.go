// Package wrong breaks a dependency rule on purpose. tools/lint-go.sh expects the linter to refuse it.
package wrong

import _ "github.com/icrona/atlas/services/edge-api/internal/adapter/http" // domain must not import an adapter
