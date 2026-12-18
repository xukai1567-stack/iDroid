// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"
)

// A preferences.plist left zero-filled holds nothing iOS can read: the refresh
// keeps the bytes for evidence and lets the system write its defaults again.
func TestSyncWifiServiceZeroFilledPreferences(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, scPrefsRelPath)
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	raw := make([]byte, 4096)
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := syncWifiService(root, true); err != nil {
		t.Fatalf("a zero-filled preferences.plist should be set aside, not fail: %v", err)
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatalf("zero-filled preferences.plist is still at its path (stat err %v)", err)
	}
	kept, err := os.ReadFile(path + ".corrupt")
	if err != nil {
		t.Fatalf("the zero-filled file was not kept: %v", err)
	}
	if len(kept) != len(raw) {
		t.Fatalf("the kept file is %d bytes, want %d", len(kept), len(raw))
	}
	for i, c := range kept {
		if c != 0 {
			t.Fatalf("the kept file changed at byte %d: %#x", i, c)
		}
	}
}

// A file that starts like a binary plist but is truncated is not zero-filled:
// the refresh still reports it and leaves it alone.
func TestSyncWifiServiceTruncatedPreferencesKept(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, scPrefsRelPath)
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	raw := []byte("bplist00\x00\x01")
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := syncWifiService(root, true); err == nil {
		t.Fatal("a truncated preferences.plist should still be reported")
	}
	if got, err := os.ReadFile(path); err != nil || string(got) != string(raw) {
		t.Fatalf("the truncated file was changed: %q, %v", got, err)
	}
}
