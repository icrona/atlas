// Package wrong breaks the boundary on purpose: a library imports a service.
package wrong

import _ "github.com/icrona/atlas/services/edge-api/stub"
