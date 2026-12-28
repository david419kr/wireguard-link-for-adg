// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package main

import (
	"archive/zip"
	"bytes"
	"io"
	"testing"
)

func TestNormalizeStoredDescriptor(t *testing.T) {
	var b bytes.Buffer
	w := zip.NewWriter(&b)
	for index, method := range []uint16{zip.Store, zip.Deflate} {
		f, err := w.CreateHeader(&zip.FileHeader{Name: []string{"first.conf", "second.conf"}[index], Method: method})
		if err != nil {
			t.Fatal(err)
		}
		if _, err = f.Write([]byte("test configuration")); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	normalized := normalizeStored(b.Bytes())
	if len(normalized) < 30 || normalized[6]&8 != 0 || normalized[22] != 18 {
		t.Fatal("missing size in local header")
	}
	r, err := zip.NewReader(bytes.NewReader(normalized), int64(len(normalized)))
	if err != nil || len(r.File) != 2 {
		t.Fatal("missing archive entries")
	}
	for _, f := range r.File {
		stream, err := f.Open()
		if err != nil {
			t.Fatal(err)
		}
		body, err := io.ReadAll(stream)
		stream.Close()
		if err != nil || string(body) != "test configuration" {
			t.Fatal("changed entry")
		}
	}
	if normalizeStored(normalized) != nil || normalizeStored([]byte("broken")) != nil {
		t.Fatal("unexpected conversion")
	}
}

func TestNormalizeStoredWithDeflatedDirectory(t *testing.T) {
	var b bytes.Buffer
	w := zip.NewWriter(&b)
	// Go's writer forces directories to STORE. Rename both headers after
	// writing a valid two-byte DEFLATE stream for an empty entry.
	dir, err := w.CreateRaw(&zip.FileHeader{Name: "folder!", Method: zip.Deflate, CompressedSize64: 2})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = dir.Write([]byte{3, 0}); err != nil {
		t.Fatal(err)
	}
	file, err := w.CreateHeader(&zip.FileHeader{Name: "folder/input.conf", Method: zip.Store})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = io.WriteString(file, "example"); err != nil {
		t.Fatal(err)
	}
	if err = w.Close(); err != nil {
		t.Fatal(err)
	}
	data := bytes.ReplaceAll(b.Bytes(), []byte("folder!"), []byte("folder/"))
	normalized := normalizeStored(data)
	r, err := zip.NewReader(bytes.NewReader(normalized), int64(len(normalized)))
	if err != nil || len(r.File) != 1 || r.File[0].Name != "folder/input.conf" {
		t.Fatal("nested profile lost")
	}
	f, err := r.File[0].Open()
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if got, err := io.ReadAll(f); err != nil || string(got) != "example" {
		t.Fatal("invalid nested content")
	}
}
