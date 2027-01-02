// Package wrong breaks a dependency rule on purpose. tools/lint-go.sh expects the linter to refuse it.
package wrong

import _ "github.com/icrona/atlas/sim/bank-sim/internal/api" // a lower layer must not import a higher one
