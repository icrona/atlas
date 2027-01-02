// Package wrong breaks the boundary on purpose: a library imports generated contract code of a service.
package wrong

import _ "github.com/icrona/atlas/services/edge-api/gen/ledgerpb"
