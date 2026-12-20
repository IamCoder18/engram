// Command engram reads and inspects Synapse recordings. It is the Go port
// of the former Java replay CLI (see internal/cli for the shared semantics).
package main

import (
	"os"

	"github.com/IamCoder18/engram/engram-cli/internal/cli"
)

func main() {
	os.Exit(cli.Run(os.Args[1:], os.Stdout, os.Stderr))
}
