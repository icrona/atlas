package libs_test

import (
	"go/parser"
	"go/token"
	"io/fs"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

// A library that imports a service ties every other service to it. The linter refuses it too; this test says so
// without Docker.
func TestSlice8_43_LibraryImportsNoServiceAndNoContractCode(t *testing.T) {
	forbidden := []string{
		"github.com/icrona/atlas/services/",
		"github.com/icrona/atlas/sim/",
		"github.com/icrona/atlas/ops/",
	}
	files := 0
	err := filepath.WalkDir(".", func(path string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if entry.IsDir() && entry.Name() == "testdata" {
			return filepath.SkipDir
		}
		if !strings.HasSuffix(path, ".go") {
			return nil
		}
		files++
		parsed, err := parser.ParseFile(token.NewFileSet(), path, nil, parser.ImportsOnly)
		if err != nil {
			return err
		}
		for _, spec := range parsed.Imports {
			imported, err := strconv.Unquote(spec.Path.Value)
			if err != nil {
				return err
			}
			for _, prefix := range forbidden {
				if strings.HasPrefix(imported, prefix) {
					t.Errorf("%s imports %s", path, imported)
				}
			}
		}
		return nil
	})
	if err != nil || files < 3 {
		t.Fatalf("read %d files: %v", files, err)
	}
}
