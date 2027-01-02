// Package wrong breaks a dependency rule on purpose. tools/lint-go.sh expects the linter to refuse it.
package wrong

import _ "github.com/icrona/atlas/sim/bank-sim/internal/delivery" // the API must not import delivery
