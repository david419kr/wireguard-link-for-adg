// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package main

import (
	"archive/zip"
	"bytes"
)

// ZipInputStream cannot determine the length of STORED entries with a
// trailing descriptor. Recover it from the central directory in memory,
// leaving decompression, CRC validation and profile limits to the importer.
func normalizeStored(data []byte) []byte {
	const limit = 8 << 20
	if len(data) > limit {
		return nil
	}
	reader, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil || len(reader.File) > 512 {
		return nil
	}
	changed := false
	for _, f := range reader.File {
		if f.Method == zip.Store && f.Flags&8 != 0 {
			if f.CompressedSize64 != f.UncompressedSize64 {
				return nil
			}
			f.Flags &^= 8
			changed = true
		}
	}
	if !changed {
		return nil
	}
	var out bytes.Buffer
	w := zip.NewWriter(&out)
	for _, f := range reader.File {
		// Some ZIP writers encode an empty directory as a DEFLATE stream.
		// Copy would write its compressed bytes to Go's directory writer.
		if f.FileInfo().IsDir() && f.UncompressedSize64 == 0 {
			continue
		}
		if f.CompressedSize64 > limit || out.Len() > limit || w.Copy(f) != nil {
			return nil
		}
	}
	if w.Close() != nil || out.Len() > limit {
		return nil
	}
	return out.Bytes()
}
