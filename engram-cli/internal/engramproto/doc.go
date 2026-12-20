// Package engramproto holds the Go protobuf bindings for
// proto/engram_recording.proto, generated with protoc-gen-go. The .proto
// file has no go_package option (the Java build uses java_package), so the
// Go import path is supplied with an M mapping on the protoc command line.
//
//go:generate protoc -I ../../../proto --go_out=. --go_opt=paths=source_relative --go_opt=Mengram_recording.proto=github.com/IamCoder18/engram/engram-cli/internal/engramproto engram_recording.proto
package engramproto
