// Package wrong breaks the boundary on purpose: an adapter imports another adapter.
package wrong

import _ "github.com/icrona/atlas/services/edge-api/internal/adapter/http"
