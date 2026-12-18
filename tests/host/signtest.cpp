// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of Mach-O ad-hoc signing (guest/installer/adhoc_sign.h): verifies SHA-256
// test vectors, signing of unsigned thin and fat arm64 Mach-O binaries, idempotency on
// already-signed binaries, safe skipping of non-Mach-O files and symlinks, atomic
// temp-file safety without colliding with existing bundle entries, and an app's main
// executable signed with a team and entitlements (XML and DER, in their special slots).
//   scripts/test-host.sh
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "../../guest/installer/adhoc_sign.h"

static int failures;

static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}

static std::string to_hex(const uint8_t* p, size_t n) {
  static const char digits[] = "0123456789abcdef";
  std::string out;
  out.reserve(n * 2);
  for (size_t i = 0; i < n; ++i) {
    out.push_back(digits[p[i] >> 4]);
    out.push_back(digits[p[i] & 0xf]);
  }
  return out;
}

static bool write_file(const std::string& path, const uint8_t* data, size_t len) {
  int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0755);
  if (fd < 0) return false;
  bool ok = adhoc_write_all(fd, data, len);
  if (close(fd) != 0) ok = false;
  return ok;
}

static bool read_file(const std::string& path, std::vector<uint8_t>* out) {
  struct stat st;
  if (lstat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return false;
  int fd = open(path.c_str(), O_RDONLY);
  if (fd < 0) return false;
  out->resize(static_cast<size_t>(st.st_size));
  bool ok = st.st_size == 0 || adhoc_read_all(fd, out->data(), out->size());
  close(fd);
  return ok;
}

static bool has_sign_temp_files(const std::string& dirpath) {
  DIR* d = opendir(dirpath.c_str());
  if (!d) return true;
  bool found = false;
  while (struct dirent* ent = readdir(d)) {
    if (strncmp(ent->d_name, ".idroid-sign.", 13) == 0) {
      found = true;
      break;
    }
  }
  closedir(d);
  return found;
}

// Builds a minimal unsigned 64-bit arm64 Mach-O with __TEXT (of `text_size`, 16 KiB aligned)
// and __LINKEDIT (of `le_size`, intentionally unaligned if desired), plus an optional
// zero-sized LC_CODE_SIGNATURE placeholder.
static std::vector<uint8_t> make_macho(uint32_t cputype, uint32_t filetype, uint64_t text_size,
                                       uint64_t le_size, bool zero_cs_placeholder = false,
                                       bool dirty_hdr_pad = false) {
  const uint64_t total = text_size + le_size;
  std::vector<uint8_t> b(static_cast<size_t>(total), 0);

  // Fill __TEXT and __LINKEDIT payloads with deterministic non-zero bytes.
  for (uint64_t i = 0x4000; i < total; ++i) b[static_cast<size_t>(i)] = static_cast<uint8_t>((i * 131u) ^ 0x5Au);

  bool has_pagezero = (filetype == ADHOC_MH_EXECUTE);
  uint32_t ncmds = (has_pagezero ? 1u : 0u) + 3u + (zero_cs_placeholder ? 1u : 0u);
  // LC_SEGMENT_64(__PAGEZERO: 72) + LC_SEGMENT_64(__TEXT + 1 sect: 152) +
  // LC_SEGMENT_64(__LINKEDIT: 72) + LC_SYMTAB(24) + optional LC_CODE_SIGNATURE(16)
  uint32_t sizeofcmds = (has_pagezero ? 72u : 0u) + 152u + 72u + 24u + (zero_cs_placeholder ? 16u : 0u);

  adhoc_put_le32(&b[0], ADHOC_MH_MAGIC_64);
  adhoc_put_le32(&b[4], cputype);
  adhoc_put_le32(&b[8], 0);
  adhoc_put_le32(&b[12], filetype);
  adhoc_put_le32(&b[16], ncmds);
  adhoc_put_le32(&b[20], sizeofcmds);
  adhoc_put_le32(&b[24], 0);
  adhoc_put_le32(&b[28], 0);

  size_t off = 32;
  uint64_t text_vm = has_pagezero ? 0x100000000ULL : 0ULL;
  if (has_pagezero) {
    adhoc_put_le32(&b[off + 0], ADHOC_LC_SEGMENT_64);
    adhoc_put_le32(&b[off + 4], 72);
    memcpy(&b[off + 8], "__PAGEZERO", 10);
    adhoc_put_le64(&b[off + 24], 0);
    adhoc_put_le64(&b[off + 32], 0x100000000ULL);
    off += 72;
  }

  // __TEXT with 1 section (__text at 0x4000)
  adhoc_put_le32(&b[off + 0], ADHOC_LC_SEGMENT_64);
  adhoc_put_le32(&b[off + 4], 152);
  memcpy(&b[off + 8], "__TEXT", 6);
  adhoc_put_le64(&b[off + 24], text_vm);
  adhoc_put_le64(&b[off + 32], text_size);
  adhoc_put_le64(&b[off + 40], 0);
  adhoc_put_le64(&b[off + 48], text_size);
  adhoc_put_le32(&b[off + 56], 5);
  adhoc_put_le32(&b[off + 60], 5);
  adhoc_put_le32(&b[off + 64], 1);
  // section_64
  memcpy(&b[off + 72], "__text", 6);
  memcpy(&b[off + 88], "__TEXT", 6);
  adhoc_put_le64(&b[off + 104], text_vm + 0x4000);
  adhoc_put_le64(&b[off + 112], text_size - 0x4000);
  adhoc_put_le32(&b[off + 120], 0x4000);
  off += 152;

  // __LINKEDIT
  adhoc_put_le32(&b[off + 0], ADHOC_LC_SEGMENT_64);
  adhoc_put_le32(&b[off + 4], 72);
  memcpy(&b[off + 8], "__LINKEDIT", 10);
  adhoc_put_le64(&b[off + 24], text_vm + text_size);
  adhoc_put_le64(&b[off + 32], adhoc_align_up(le_size, 0x4000));
  adhoc_put_le64(&b[off + 40], text_size);
  adhoc_put_le64(&b[off + 48], le_size);
  adhoc_put_le32(&b[off + 56], 1);
  adhoc_put_le32(&b[off + 60], 1);
  off += 72;

  // LC_SYMTAB pointing inside __LINKEDIT
  adhoc_put_le32(&b[off + 0], ADHOC_LC_SYMTAB);
  adhoc_put_le32(&b[off + 4], 24);
  adhoc_put_le32(&b[off + 8], static_cast<uint32_t>(text_size));
  adhoc_put_le32(&b[off + 12], 1);
  adhoc_put_le32(&b[off + 16], static_cast<uint32_t>(text_size + 16));
  adhoc_put_le32(&b[off + 20], static_cast<uint32_t>(le_size - 16));
  off += 24;

  if (zero_cs_placeholder) {
    adhoc_put_le32(&b[off + 0], ADHOC_LC_CODE_SIGNATURE);
    adhoc_put_le32(&b[off + 4], 16);
    adhoc_put_le32(&b[off + 8], 0);
    adhoc_put_le32(&b[off + 12], 0);
    off += 16;
  }

  if (dirty_hdr_pad) b[off + 3] = 0xFF;
  return b;
}

static bool verify_signed_slice(const uint8_t* d, size_t len, const char* want_ident,
                                uint64_t want_exec_flags) {
  if (len < 32 || adhoc_le32(d) != ADHOC_MH_MAGIC_64) return false;
  uint32_t ncmds = adhoc_le32(d + 16), sizeofcmds = adhoc_le32(d + 20);
  if (32u + sizeofcmds > len) return false;

  bool found_cs = false, found_le = false;
  uint32_t cs_off = 0, cs_sz = 0;
  uint64_t le_vmsz = 0, le_foff = 0, le_fsz = 0;

  size_t off = 32;
  for (uint32_t i = 0; i < ncmds; ++i) {
    uint32_t cmd = adhoc_le32(d + off), csz = adhoc_le32(d + off + 4);
    if (cmd == ADHOC_LC_CODE_SIGNATURE) {
      found_cs = true;
      cs_off = adhoc_le32(d + off + 8);
      cs_sz = adhoc_le32(d + off + 12);
    } else if (cmd == ADHOC_LC_SEGMENT_64 && strncmp((const char*)(d + off + 8), "__LINKEDIT", 16) == 0) {
      found_le = true;
      le_vmsz = adhoc_le64(d + off + 32);
      le_foff = adhoc_le64(d + off + 40);
      le_fsz = adhoc_le64(d + off + 48);
    }
    off += csz;
  }
  if (!found_cs || !found_le || off != 32u + sizeofcmds) return false;
  if ((cs_off & 15u) != 0 || (uint64_t)cs_off + cs_sz != len) return false;
  if (le_foff + le_fsz != len || (le_vmsz & 0x3FFFu) != 0 || le_vmsz < le_fsz) return false;

  const uint8_t* sb = d + cs_off;
  if (adhoc_be32(sb) != ADHOC_CSMAGIC_EMBEDDED_SIGNATURE) return false;
  uint32_t sb_len = adhoc_be32(sb + 4), count = adhoc_be32(sb + 8);
  if (sb_len > cs_sz || count != 1) return false;
  uint32_t btype = adhoc_be32(sb + 12), boff = adhoc_be32(sb + 16);
  if (btype != 0 || boff + 88 > sb_len) return false;

  const uint8_t* cd = sb + boff;
  if (adhoc_be32(cd) != ADHOC_CSMAGIC_CODEDIRECTORY) return false;
  uint32_t cd_len = adhoc_be32(cd + 4);
  if (boff + cd_len > sb_len) return false;
  if (adhoc_be32(cd + 8) != ADHOC_CS_VERSION) return false;
  if (adhoc_be32(cd + 12) != ADHOC_CS_ADHOC) return false;
  uint32_t hash_off = adhoc_be32(cd + 16);
  uint32_t ident_off = adhoc_be32(cd + 20);
  uint32_t n_spec = adhoc_be32(cd + 24);
  uint32_t n_code = adhoc_be32(cd + 28);
  uint32_t code_limit = adhoc_be32(cd + 32);
  if (n_spec != 0 || code_limit != cs_off) return false;
  if (cd[36] != 32 || cd[37] != 2 || cd[39] != 14) return false;
  uint64_t exec_flags = ((uint64_t)adhoc_be32(cd + 80) << 32) | adhoc_be32(cd + 84);
  if (exec_flags != want_exec_flags) return false;
  if (strcmp((const char*)(cd + ident_off), want_ident) != 0) return false;

  uint32_t expect_slots = (code_limit + 16384u - 1u) / 16384u;
  if (n_code != expect_slots) return false;
  for (uint32_t i = 0; i < n_code; ++i) {
    size_t start = (size_t)i * 16384u;
    size_t chunk = (code_limit - start) < 16384u ? (code_limit - start) : 16384u;
    uint8_t expect[32];
    adhoc_sha256(d + start, chunk, expect);
    if (memcmp(cd + hash_off + (size_t)i * 32u, expect, 32) != 0) return false;
  }
  return true;
}

static bool verify_entitled_slice(const uint8_t* d, size_t len, const char* want_ident,
                                  const char* want_team, const uint8_t* want_xml,
                                  size_t want_xml_len, const uint8_t* want_der,
                                  size_t want_der_len, uint64_t want_exec_flags) {
  if (len < 32 || adhoc_le32(d) != ADHOC_MH_MAGIC_64) return false;
  uint32_t ncmds = adhoc_le32(d + 16), sizeofcmds = adhoc_le32(d + 20);
  if (32u + sizeofcmds > len) return false;

  bool found_cs = false, found_le = false;
  uint32_t cs_off = 0, cs_sz = 0;
  uint64_t le_vmsz = 0, le_foff = 0, le_fsz = 0;

  size_t off = 32;
  for (uint32_t i = 0; i < ncmds; ++i) {
    uint32_t cmd = adhoc_le32(d + off), csz = adhoc_le32(d + off + 4);
    if (cmd == ADHOC_LC_CODE_SIGNATURE) {
      found_cs = true;
      cs_off = adhoc_le32(d + off + 8);
      cs_sz = adhoc_le32(d + off + 12);
    } else if (cmd == ADHOC_LC_SEGMENT_64 &&
               strncmp((const char*)(d + off + 8), "__LINKEDIT", 16) == 0) {
      found_le = true;
      le_vmsz = adhoc_le64(d + off + 32);
      le_foff = adhoc_le64(d + off + 40);
      le_fsz = adhoc_le64(d + off + 48);
    }
    off += csz;
  }
  if (!found_cs || !found_le || off != 32u + sizeofcmds) return false;
  if ((cs_off & 15u) != 0 || (uint64_t)cs_off + cs_sz != len) return false;
  if (le_foff + le_fsz != len || (le_vmsz & 0x3FFFu) != 0 || le_vmsz < le_fsz) return false;

  const uint8_t* sb = d + cs_off;
  if (adhoc_be32(sb) != ADHOC_CSMAGIC_EMBEDDED_SIGNATURE) return false;
  uint32_t sb_len = adhoc_be32(sb + 4), count = adhoc_be32(sb + 8);
  if (sb_len > cs_sz || count != 4) return false;

  static const uint32_t kTypes[4] = {0, 2, 5, 7};
  static const uint32_t kMagics[4] = {ADHOC_CSMAGIC_CODEDIRECTORY, ADHOC_CSMAGIC_REQUIREMENTS,
                                      ADHOC_CSMAGIC_EMBEDDED_ENTITLEMENTS,
                                      ADHOC_CSMAGIC_EMBEDDED_DER_ENTITLEMENTS};
  const uint8_t* blobs[4] = {};
  for (int i = 0; i < 4; ++i) {
    if (adhoc_be32(sb + 12 + i * 8) != kTypes[i]) return false;
    uint32_t boff = adhoc_be32(sb + 16 + i * 8);
    if (boff + 8 > sb_len) return false;
    blobs[i] = sb + boff;
    if (adhoc_be32(blobs[i]) != kMagics[i]) return false;
  }
  const uint8_t* cd = blobs[0];
  uint32_t hash_off = adhoc_be32(cd + 16), ident_off = adhoc_be32(cd + 20);
  uint32_t n_spec = adhoc_be32(cd + 24), n_code = adhoc_be32(cd + 28);
  uint32_t code_limit = adhoc_be32(cd + 32), team_off = adhoc_be32(cd + 48);
  if (n_spec != 7 || code_limit != cs_off || !team_off) return false;
  uint64_t exec_flags = ((uint64_t)adhoc_be32(cd + 80) << 32) | adhoc_be32(cd + 84);
  if (exec_flags != want_exec_flags) return false;
  if (strcmp((const char*)(cd + ident_off), want_ident) != 0) return false;
  if (strcmp((const char*)(cd + team_off), want_team) != 0) return false;
  if (adhoc_be32(blobs[2] + 4) != 8 + want_xml_len ||
      memcmp(blobs[2] + 8, want_xml, want_xml_len) != 0) {
    return false;
  }
  if (adhoc_be32(blobs[3] + 4) != 8 + want_der_len ||
      memcmp(blobs[3] + 8, want_der, want_der_len) != 0) {
    return false;
  }
  for (uint32_t slot = 1; slot <= 7; ++slot) {
    uint8_t want[32] = {};
    int i = slot == 2 ? 1 : slot == 5 ? 2 : slot == 7 ? 3 : -1;
    if (i > 0) adhoc_sha256(blobs[i], adhoc_be32(blobs[i] + 4), want);
    if (memcmp(cd + hash_off - slot * 32, want, 32) != 0) return false;
  }
  uint32_t expect_slots = (code_limit + 16384u - 1u) / 16384u;
  if (n_code != expect_slots) return false;
  for (uint32_t i = 0; i < n_code; ++i) {
    size_t start = (size_t)i * 16384u;
    size_t chunk = (code_limit - start) < 16384u ? (code_limit - start) : 16384u;
    uint8_t expect[32];
    adhoc_sha256(d + start, chunk, expect);
    if (memcmp(cd + hash_off + (size_t)i * 32u, expect, 32) != 0) return false;
  }
  return true;
}

// The first well-formed blob of `magic` in a signed image, or nullptr.
static const uint8_t* find_blob(const std::vector<uint8_t>& b, uint32_t magic, uint32_t* len) {
  for (size_t i = 0; i + 8 <= b.size(); ++i) {
    if (adhoc_be32(b.data() + i) == magic) {
      uint32_t n = adhoc_be32(b.data() + i + 4);
      if (n >= 8 && i + n <= b.size()) {
        *len = n;
        return b.data() + i;
      }
    }
  }
  return nullptr;
}

int main() {
  // 1. SHA-256 NIST test vectors
  {
    uint8_t h[32];
    adhoc_sha256(reinterpret_cast<const uint8_t*>(""), 0, h);
    check(to_hex(h, 32) == "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
          "sha256 empty string");
    adhoc_sha256(reinterpret_cast<const uint8_t*>("abc"), 3, h);
    check(to_hex(h, 32) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
          "sha256 abc");
    const char* s56 = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
    adhoc_sha256(reinterpret_cast<const uint8_t*>(s56), strlen(s56), h);
    check(to_hex(h, 32) == "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
          "sha256 56-byte two-block padding");
  }

  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char dir[256];
  snprintf(dir, sizeof dir, "%s/signtest.XXXXXX", tmp);
  if (!mkdtemp(dir)) {
    perror("mkdtemp");
    return 2;
  }

  // 2. Thin unsigned arm64 MH_EXECUTE (multi-page, unaligned __LINKEDIT end)
  {
    std::string p = std::string(dir) + "/Runner";
    auto raw = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_EXECUTE, 0x8000, 0x124);
    check(write_file(p, raw.data(), raw.size()), "write thin MH_EXECUTE");
    check(adhoc_sign_file(p.c_str(), "com.example.app") == ADHOC_SIGN_SIGNED, "sign thin MH_EXECUTE");
    std::vector<uint8_t> signed_bytes;
    check(read_file(p, &signed_bytes), "read signed MH_EXECUTE");
    check(verify_signed_slice(signed_bytes.data(), signed_bytes.size(), "com.example.app", 1),
          "verify signed MH_EXECUTE hashes & layout");
    check(adhoc_sign_file(p.c_str(), "com.example.app") == ADHOC_SIGN_SKIPPED,
          "idempotent re-sign skips already-signed MH_EXECUTE");
    std::vector<uint8_t> after;
    check(read_file(p, &after) && after == signed_bytes, "re-sign left bytes untouched");
    unlink(p.c_str());
  }

  // Check both encodings of the optional app group used by the host installer.
  {
    uint8_t *xml = nullptr, *der = nullptr;
    size_t xml_len = 0, der_len = 0;
    AdhocPlistVal *from_xml = nullptr, *from_der = nullptr;
    check(adhoc_app_entitlements_with_group("IDROIDAPPS", "dev.demo.widget", "group.dev.demo",
                                           &xml, &xml_len, &der, &der_len) &&
              adhoc_plist_parse_xml(xml, xml_len, &from_xml) &&
              adhoc_plist_parse_der(der, der_len, &from_der) &&
              adhoc_plist_equal(from_xml, from_der),
          "shared app group matches in XML and DER");
    adhoc_plist_free(from_xml);
    adhoc_plist_free(from_der);
    free(xml);
    free(der);
  }

  // 2b. An app's entitlements, and a main executable signed with them and a team
  {
    uint8_t *xml = nullptr, *der = nullptr;
    size_t xml_len = 0, der_len = 0;
    check(adhoc_app_entitlements("IDROIDAPPS", "com.example.app", &xml, &xml_len, &der, &der_len),
          "build app entitlements");
    // What macOS codesign(1) writes as the DER entitlements for the same plist.
    check(to_hex(der, der_len) ==
              "7081a7020101b081a130340c166170706c69636174696f6e2d6964656e7469666965720c1a4944524f4944"
              "415050532e636f6d2e6578616d706c652e61707030310c23636f6d2e6170706c652e646576656c6f706572"
              "2e7465616d2d6964656e7469666965720c0a4944524f49444150505330360c166b6579636861696e2d6163"
              "636573732d67726f757073301c0c1a4944524f4944415050532e636f6d2e6578616d706c652e617070",
          "DER entitlements match codesign's");
    std::string x(reinterpret_cast<const char*>(xml), xml_len);
    check(x.find("<key>keychain-access-groups</key>\n\t<array>\n\t\t<string>IDROIDAPPS.com.example.app</string>") !=
                  std::string::npos &&
              x.find("<key>application-identifier</key>\n\t<string>IDROIDAPPS.com.example.app</string>") !=
                  std::string::npos,
          "XML entitlements name the access group and application identifier");
    uint8_t *x2 = nullptr, *d2 = nullptr;
    size_t x2_len = 0, d2_len = 0;
    check(adhoc_app_entitlements("T", "a<b&c", &x2, &x2_len, &d2, &d2_len) &&
              std::string(reinterpret_cast<const char*>(x2), x2_len).find("T.a&lt;b&amp;c") != std::string::npos,
          "XML entitlements escape markup");
    free(x2);
    free(d2);

    std::string p = std::string(dir) + "/Entitled";
    auto raw = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_EXECUTE, 0x8000, 0x124);
    check(write_file(p, raw.data(), raw.size()), "write entitled MH_EXECUTE");
    struct AdhocSignInfo info = {
        "com.example.app", "IDROIDAPPS", xml, xml_len, der, der_len, false};
    check(adhoc_sign_file_info(p.c_str(), &info) == ADHOC_SIGN_SIGNED, "sign MH_EXECUTE with entitlements");
    std::vector<uint8_t> b;
    check(read_file(p, &b), "read entitled MH_EXECUTE");
    // LC_CODE_SIGNATURE is the last load command added.
    uint32_t sizeofcmds = adhoc_le32(&b[20]);
    const uint8_t* lc = &b[32 + sizeofcmds - 16];
    bool ok = adhoc_le32(lc) == ADHOC_LC_CODE_SIGNATURE;
    uint32_t cs_off = adhoc_le32(lc + 8), cs_size = adhoc_le32(lc + 12);
    ok = ok && (uint64_t)cs_off + cs_size == b.size();
    const uint8_t* sb = ok ? &b[cs_off] : nullptr;
    ok = ok && adhoc_be32(sb) == ADHOC_CSMAGIC_EMBEDDED_SIGNATURE && adhoc_be32(sb + 8) == 4;
    static const uint32_t kTypes[4] = {0, 2, 5, 7};
    static const uint32_t kMagics[4] = {ADHOC_CSMAGIC_CODEDIRECTORY, ADHOC_CSMAGIC_REQUIREMENTS,
                                        ADHOC_CSMAGIC_EMBEDDED_ENTITLEMENTS,
                                        ADHOC_CSMAGIC_EMBEDDED_DER_ENTITLEMENTS};
    const uint8_t* blobs[4] = {};
    for (int i = 0; ok && i < 4; ++i) {
      ok = adhoc_be32(sb + 12 + i * 8) == kTypes[i];
      blobs[i] = sb + adhoc_be32(sb + 16 + i * 8);
      ok = ok && adhoc_be32(blobs[i]) == kMagics[i];
    }
    check(ok, "superblob holds CodeDirectory, requirements, XML and DER entitlements");
    if (ok) {
      const uint8_t* cd = blobs[0];
      uint32_t hash_off = adhoc_be32(cd + 16), n_spec = adhoc_be32(cd + 24), team_off = adhoc_be32(cd + 48);
      check(n_spec == 7, "CodeDirectory has 7 special slots");
      check(team_off && strcmp(reinterpret_cast<const char*>(cd + team_off), "IDROIDAPPS") == 0,
            "CodeDirectory names the team");
      check(strcmp(reinterpret_cast<const char*>(cd + adhoc_be32(cd + 20)), "com.example.app") == 0,
            "CodeDirectory keeps the identifier");
      check(adhoc_be32(blobs[2] + 4) == 8 + xml_len && memcmp(blobs[2] + 8, xml, xml_len) == 0 &&
                adhoc_be32(blobs[3] + 4) == 8 + der_len && memcmp(blobs[3] + 8, der, der_len) == 0,
            "entitlement blobs carry the payloads");
      bool slots = true;
      for (uint32_t slot = 1; slot <= 7; ++slot) {
        uint8_t want[32] = {};
        int i = slot == 2 ? 1 : slot == 5 ? 2 : slot == 7 ? 3 : -1;
        if (i > 0) adhoc_sha256(blobs[i], adhoc_be32(blobs[i] + 4), want);
        slots = slots && memcmp(cd + hash_off - slot * 32, want, 32) == 0;
      }
      check(slots, "special slots hash the blobs present, zero otherwise");
      uint8_t first[32];
      adhoc_sha256(b.data(), 16384, first);
      check(memcmp(cd + hash_off, first, 32) == 0, "code slot 0 follows the special slots");
    }
    free(xml);
    free(der);
    unlink(p.c_str());
  }

  // 2c. Already-signed binaries missing keychain entitlements are re-signed; binaries
  //     whose DER already carries them (or that have non-zero trailing data) stay untouched.
  {
    uint8_t *xml = nullptr, *der = nullptr;
    size_t xml_len = 0, der_len = 0;
    check(adhoc_app_entitlements("IDROIDAPPS", "com.example.app", &xml, &xml_len, &der, &der_len),
          "2c: build app entitlements");
    struct AdhocSignInfo app_info = {
        "com.example.app", "IDROIDAPPS", xml, xml_len, der, der_len, false};

    // 2c-1 & 2c-2: Ad-hoc signed with no entitlements -> re-signed in place, then idempotent.
    std::string p1 = std::string(dir) + "/SignedNoEnts";
    auto raw1 = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_EXECUTE, 0x8000, 0x124);
    uint32_t orig_ncmds = adhoc_le32(&raw1[16]);
    check(write_file(p1, raw1.data(), raw1.size()), "2c: write MH_EXECUTE");
    check(adhoc_sign_file(p1.c_str(), "com.example.app") == ADHOC_SIGN_SIGNED,
          "2c: pre-sign without entitlements");
    uint32_t signed_ncmds = orig_ncmds + 1u;
    check(adhoc_sign_file_info(p1.c_str(), &app_info) == ADHOC_SIGN_SIGNED,
          "2c: re-sign already-signed MH_EXECUTE missing entitlements");
    std::vector<uint8_t> b1;
    check(read_file(p1, &b1), "2c: read re-signed MH_EXECUTE");
    check(adhoc_le32(&b1[16]) == signed_ncmds, "2c: existing LC_CODE_SIGNATURE reused");
    check(verify_entitled_slice(b1.data(), b1.size(), "com.example.app", "IDROIDAPPS", xml, xml_len,
                                der, der_len, 1),
          "2c: verify re-signed MH_EXECUTE SuperBlob, special slots, code slots, __LINKEDIT");
    check(adhoc_sign_file_info(p1.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: second re-sign is idempotent");
    std::vector<uint8_t> b1_again;
    check(read_file(p1, &b1_again) && b1_again == b1, "2c: idempotent re-sign left bytes untouched");
    unlink(p1.c_str());

    // 2c-3: Existing non-keychain capabilities (app groups, booleans, ints, nested dicts—even if a
    //       nested dict uses key "application-identifier") are preserved and merged with keychain
    //       entitlements in both XML and DER.
    std::string p2 = std::string(dir) + "/NonKeychainEnts";
    check(write_file(p2, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for non-keychain ents");
    static const char kOtherXml[] =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        "<plist version=\"1.0\"><dict>"
        "<key>com.apple.security.application-groups</key>"
        "<array><string>group.example.shared</string></array>"
        "<key>get-task-allow</key><true/>"
        "<key>beta-flag</key><false/>"
        "<key>max-items</key><integer>-42</integer>"
        "<key>nested</key><dict><key>application-identifier</key><string>ignored</string></dict>"
        "</dict></plist>\n";
    struct AdhocSignInfo other_info = {
        "com.example.app", nullptr, reinterpret_cast<const uint8_t*>(kOtherXml), strlen(kOtherXml),
        nullptr, 0, false};
    check(adhoc_sign_file_info(p2.c_str(), &other_info) == ADHOC_SIGN_SIGNED,
          "2c: pre-sign with non-keychain XML entitlements");
    check(adhoc_sign_file_info(p2.c_str(), &app_info) == ADHOC_SIGN_SIGNED,
          "2c: re-sign binary with non-keychain XML entitlements");

    struct AdhocPlistVal *exp_dict = nullptr, *app_dict = nullptr;
    check(adhoc_plist_parse_xml(reinterpret_cast<const uint8_t*>(kOtherXml), strlen(kOtherXml),
                                &exp_dict) &&
              adhoc_plist_parse_xml(xml, xml_len, &app_dict),
          "2c: parse expected XML dictionaries for merge check");
    for (size_t i = 0; i < app_dict->u.dict.count; ++i) {
      struct AdhocPlistVal* cl = adhoc_plist_clone(app_dict->u.dict.entries[i].val);
      check(cl && adhoc_plist_dict_put(exp_dict, app_dict->u.dict.entries[i].key, cl),
            "2c: merge expected dictionary");
    }
    adhoc_plist_sort(exp_dict);
    uint8_t *m_xml = nullptr, *m_der = nullptr;
    size_t m_xml_len = 0, m_der_len = 0;
    check(adhoc_plist_emit(exp_dict, &m_xml, &m_xml_len, &m_der, &m_der_len),
          "2c: emit expected merged XML+DER");
    struct AdhocPlistVal* roundtrip_der = nullptr;
    check(adhoc_plist_parse_der(m_der, m_der_len, &roundtrip_der) &&
              adhoc_plist_has_keychain(roundtrip_der) &&
              adhoc_plist_dict_find(roundtrip_der, "com.apple.security.application-groups") !=
                  nullptr &&
              adhoc_plist_dict_find(roundtrip_der, "max-items")->u.i == -42 &&
              adhoc_plist_dict_find(roundtrip_der, "get-task-allow")->u.b == true &&
              adhoc_plist_dict_find(roundtrip_der, "beta-flag")->u.b == false &&
              adhoc_plist_dict_find(roundtrip_der, "nested") != nullptr,
          "2c: merged DER round-trips all existing and keychain entitlements");
    std::vector<uint8_t> b2;
    check(read_file(p2, &b2) &&
              verify_entitled_slice(b2.data(), b2.size(), "com.example.app", "IDROIDAPPS", m_xml,
                                    m_xml_len, m_der, m_der_len, 1),
          "2c: merged re-sign preserved unrelated entitlements cleanly");
    check(adhoc_sign_file_info(p2.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: merged binary is idempotent on second pass");
    adhoc_plist_free(exp_dict);
    adhoc_plist_free(app_dict);
    adhoc_plist_free(roundtrip_der);
    free(m_xml);
    free(m_der);
    unlink(p2.c_str());

    // 2c-3b: Unsupported entitlement plist type (e.g. <data>) must preserve original signature.
    std::string p2_data = std::string(dir) + "/UnsupportedDataEnts";
    check(write_file(p2_data, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for <data> test");
    static const char kDataXml[] =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        "<plist version=\"1.0\"><dict><key>blob</key><data>AAAA</data></dict></plist>\n";
    struct AdhocSignInfo data_info = {
        "com.example.app", nullptr, reinterpret_cast<const uint8_t*>(kDataXml), strlen(kDataXml),
        nullptr, 0, false};
    check(adhoc_sign_file_info(p2_data.c_str(), &data_info) == ADHOC_SIGN_SIGNED,
          "2c: pre-sign with <data> entitlement");
    std::vector<uint8_t> data_before, data_after;
    check(read_file(p2_data, &data_before), "2c: read binary with <data> entitlement");
    check(adhoc_sign_file_info(p2_data.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: skip re-signing when existing entitlements use unsupported <data>");
    check(read_file(p2_data, &data_after) && data_after == data_before,
          "2c: binary with <data> entitlement left untouched");
    unlink(p2_data.c_str());

    // 2c-3d: Conflicting XML and DER entitlement values must skip re-signing and stay untouched.
    static const char kXmlGroupA[] =
        "<plist version=\"1.0\"><dict>"
        "<key>com.apple.security.application-groups</key>"
        "<array><string>group.a</string></array>"
        "</dict></plist>\n";
    static const char kDerGroupsAB[] =
        "<plist version=\"1.0\"><dict>"
        "<key>com.apple.security.application-groups</key>"
        "<array><string>group.a</string><string>group.b</string></array>"
        "</dict></plist>\n";
    struct AdhocPlistVal* der_ab_ast = nullptr;
    check(adhoc_plist_parse_xml(reinterpret_cast<const uint8_t*>(kDerGroupsAB),
                                strlen(kDerGroupsAB), &der_ab_ast),
          "2c: parse dual-encoding conflict DER plist");
    adhoc_plist_sort(der_ab_ast);
    uint8_t *ab_unused_xml = nullptr, *ab_der = nullptr;
    size_t ab_unused_xml_len = 0, ab_der_len = 0;
    check(adhoc_plist_emit(der_ab_ast, &ab_unused_xml, &ab_unused_xml_len, &ab_der, &ab_der_len),
          "2c: emit conflicting DER entitlements");
    std::string p_conflict = std::string(dir) + "/XmlDerConflict";
    check(write_file(p_conflict, raw1.data(), raw1.size()),
          "2c: write MH_EXECUTE for XML/DER conflict");
    struct AdhocSignInfo conflict_pre = {
        "com.example.app", nullptr, reinterpret_cast<const uint8_t*>(kXmlGroupA),
        strlen(kXmlGroupA), ab_der, ab_der_len, false};
    check(adhoc_sign_file_info(p_conflict.c_str(), &conflict_pre) == ADHOC_SIGN_SIGNED,
          "2c: pre-sign with conflicting XML and DER application-groups");
    std::vector<uint8_t> conflict_before, conflict_after;
    check(read_file(p_conflict, &conflict_before), "2c: read conflicting dual-encoding binary");
    check(adhoc_sign_file_info(p_conflict.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: skip re-signing when XML and DER entitlement values conflict");
    check(read_file(p_conflict, &conflict_after) && conflict_after == conflict_before,
          "2c: conflicting dual-encoding binary left untouched");
    adhoc_plist_free(der_ab_ast);
    free(ab_unused_xml);
    free(ab_der);
    unlink(p_conflict.c_str());

    // 2c-3c: Bundled Assistant pattern: existing Folder.entitlements + keep_existing_signature=true
    //        must leave signature untouched byte-for-byte.
    std::string p_assist = std::string(dir) + "/Folder";
    check(write_file(p_assist, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for Assistant");
    static const char kFolderXml[] =
        "<plist version=\"1.0\"><dict>"
        "<key>com.apple.security.application-groups</key>"
        "<array><string>group.dev.idroid.install.folder</string></array>"
        "</dict></plist>\n";
    struct AdhocSignInfo folder_pre = {
        "dev.idroid.install.folder", nullptr, reinterpret_cast<const uint8_t*>(kFolderXml),
        strlen(kFolderXml), nullptr, 0, false};
    check(adhoc_sign_file_info(p_assist.c_str(), &folder_pre) == ADHOC_SIGN_SIGNED,
          "2c: pre-sign Assistant extension");
    std::vector<uint8_t> assist_before, assist_after;
    check(read_file(p_assist, &assist_before), "2c: read Assistant binary");
    struct AdhocSignInfo assist_keep = {
        "dev.idroid.install.folder", "IDROIDAPPS", xml, xml_len, der, der_len, true};
    check(adhoc_sign_file_info(p_assist.c_str(), &assist_keep) == ADHOC_SIGN_SKIPPED,
          "2c: skip bundled Assistant when keep_existing_signature is set");
    check(read_file(p_assist, &assist_after) && assist_after == assist_before,
          "2c: bundled Assistant bytes left untouched");
    unlink(p_assist.c_str());

    // 2c-4: Larger existing signature (4 KiB XML comment padding + get-task-allow) shrinks
    //       cleanly while preserving get-task-allow.
    std::string p3 = std::string(dir) + "/LargeSig";
    std::string big_xml_str = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!-- " +
                              std::string(4096u, ' ') +
                              " -->\n<plist version=\"1.0\"><dict>"
                              "<key>get-task-allow</key><true/></dict></plist>\n";
    struct AdhocSignInfo big_info = {
        "com.example.app", "TEAMBIG", reinterpret_cast<const uint8_t*>(big_xml_str.data()),
        big_xml_str.size(), nullptr, 0, false};
    check(write_file(p3, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for large sig");
    check(adhoc_sign_file_info(p3.c_str(), &big_info) == ADHOC_SIGN_SIGNED,
          "2c: pre-sign with oversized non-keychain signature");
    std::vector<uint8_t> big_before;
    check(read_file(p3, &big_before), "2c: read oversized signed binary");
    check(adhoc_sign_file_info(p3.c_str(), &app_info) == ADHOC_SIGN_SIGNED,
          "2c: shrink-replace oversized signature while merging entitlements");
    struct AdhocPlistVal *big_exp = nullptr, *app_dict2 = nullptr;
    check(adhoc_plist_parse_xml(reinterpret_cast<const uint8_t*>(big_xml_str.data()),
                                big_xml_str.size(), &big_exp) &&
              adhoc_plist_parse_xml(xml, xml_len, &app_dict2),
          "2c: parse oversized expected XML");
    for (size_t i = 0; i < app_dict2->u.dict.count; ++i) {
      struct AdhocPlistVal* cl = adhoc_plist_clone(app_dict2->u.dict.entries[i].val);
      check(cl && adhoc_plist_dict_put(big_exp, app_dict2->u.dict.entries[i].key, cl),
            "2c: merge oversized expected dict");
    }
    adhoc_plist_sort(big_exp);
    uint8_t *big_mx = nullptr, *big_md = nullptr;
    size_t big_mx_len = 0, big_md_len = 0;
    check(adhoc_plist_emit(big_exp, &big_mx, &big_mx_len, &big_md, &big_md_len),
          "2c: emit oversized expected merged ents");
    std::vector<uint8_t> big_after;
    check(read_file(p3, &big_after) && big_after.size() < big_before.size() &&
              verify_entitled_slice(big_after.data(), big_after.size(), "com.example.app",
                                    "IDROIDAPPS", big_mx, big_mx_len, big_md, big_md_len, 1),
          "2c: oversized signature shrank cleanly with valid hashes and __LINKEDIT");
    adhoc_plist_free(big_exp);
    adhoc_plist_free(app_dict2);
    unlink(p3.c_str());

    // 2c-5: XML parsing edge cases:
    //   (a) Existing XML keychain entitlements without DER -> re-signed: SecTask reads
    //       only the DER blob on a device, so XML alone leaves the app with none.
    //   (b) Alternate valid formatting (<key >application-identifier</key>) -> recognized.
    //   (c) Commented-out <!-- <key>application-identifier</key> --> -> NOT mistaken; re-signed!
    uint8_t *orig_xml = nullptr, *orig_der = nullptr;
    size_t orig_xml_len = 0, orig_der_len = 0;
    check(adhoc_app_entitlements("ORIGTEAM1", "com.example.app", &orig_xml, &orig_xml_len, &orig_der,
                                 &orig_der_len),
          "2c: build original XML keychain entitlements");
    std::string p4 = std::string(dir) + "/HasXmlKeychain";
    check(write_file(p4, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for existing XML ents");
    struct AdhocSignInfo xml_only_info = {"com.example.app", "ORIGTEAM1", orig_xml, orig_xml_len,
                                          nullptr, 0, false};
    check(adhoc_sign_file_info(p4.c_str(), &xml_only_info) == ADHOC_SIGN_SIGNED,
          "2c: sign with XML-only application-identifier entitlement");
    std::vector<uint8_t> xml_before, xml_after;
    check(read_file(p4, &xml_before), "2c: read XML-only signed binary");
    check(adhoc_sign_file_info(p4.c_str(), &app_info) == ADHOC_SIGN_SIGNED,
          "2c: re-sign XML-only keychain binary so SecTask has DER entitlements");
    check(read_file(p4, &xml_after) && xml_after != xml_before,
          "2c: XML-only keychain binary was replaced");
    uint32_t added_der_len = 0;
    const uint8_t* added_der =
        find_blob(xml_after, ADHOC_CSMAGIC_EMBEDDED_DER_ENTITLEMENTS, &added_der_len);
    struct AdhocPlistVal* added_der_dict = nullptr;
    check(added_der &&
              adhoc_plist_parse_der(added_der + 8, added_der_len - 8, &added_der_dict) &&
              adhoc_plist_has_keychain(added_der_dict),
          "2c: the added DER blob carries the keychain entitlements");
    adhoc_plist_free(added_der_dict);
    check(adhoc_sign_file_info(p4.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: dual-encoded binary is idempotent on the next pass");
    unlink(p4.c_str());

    std::string p4_ws = std::string(dir) + "/HasXmlWsKeychain";
    check(write_file(p4_ws, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for <key > test");
    static const char kWsXml[] =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        "<plist version=\"1.0\"><dict><key >application-identifier</key>"
        "<string>ORIGTEAM1.com.example.app</string></dict></plist>\n";
    struct AdhocSignInfo ws_info = {
        "com.example.app", "ORIGTEAM1", reinterpret_cast<const uint8_t*>(kWsXml), strlen(kWsXml),
        nullptr, 0, false};
    check(adhoc_sign_file_info(p4_ws.c_str(), &ws_info) == ADHOC_SIGN_SIGNED,
          "2c: sign with <key >application-identifier</key>");
    std::vector<uint8_t> ws_before, ws_after;
    check(read_file(p4_ws, &ws_before), "2c: read <key > signed binary");
    check(adhoc_sign_file_info(p4_ws.c_str(), &app_info) == ADHOC_SIGN_SIGNED,
          "2c: <key >application-identifier</key> is recognized, and DER added");
    check(read_file(p4_ws, &ws_after) && ws_after != ws_before,
          "2c: <key > XML-only binary was replaced");
    check(adhoc_sign_file_info(p4_ws.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: <key > dual-encoded binary is idempotent");
    unlink(p4_ws.c_str());

    std::string p4_cmt = std::string(dir) + "/CommentedKeychain";
    check(write_file(p4_cmt, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for comment test");
    static const char kCommentXml[] =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        "<plist version=\"1.0\"><dict>\n"
        "<!-- <key>application-identifier</key><string>fake</string> -->\n"
        "<key>get-task-allow</key><true/>\n"
        "</dict></plist>\n";
    struct AdhocSignInfo cmt_info = {
        "com.example.app", nullptr, reinterpret_cast<const uint8_t*>(kCommentXml),
        strlen(kCommentXml), nullptr, 0, false};
    check(adhoc_sign_file_info(p4_cmt.c_str(), &cmt_info) == ADHOC_SIGN_SIGNED,
          "2c: sign with commented-out application-identifier");
    check(adhoc_sign_file_info(p4_cmt.c_str(), &app_info) == ADHOC_SIGN_SIGNED,
          "2c: commented-out keychain key does not block re-signing");
    std::vector<uint8_t> cmt_after;
    check(read_file(p4_cmt, &cmt_after) &&
              verify_entitled_slice(cmt_after.data(), cmt_after.size(), "com.example.app",
                                    "IDROIDAPPS", big_mx, big_mx_len, big_md, big_md_len, 1),
          "2c: commented-out keychain test merged real get-task-allow + keychain entitlements");
    free(big_mx);
    free(big_md);
    unlink(p4_cmt.c_str());

    // 2c-5d: DER-only entitlements (both with and without keychain entitlements).
    std::string p4_der = std::string(dir) + "/DerOnlyKeychain";
    check(write_file(p4_der, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for DER-only test");
    struct AdhocSignInfo der_only_info = {"com.example.app", "ORIGTEAM1", nullptr, 0, orig_der,
                                          orig_der_len, false};
    check(adhoc_sign_file_info(p4_der.c_str(), &der_only_info) == ADHOC_SIGN_SIGNED,
          "2c: sign with DER-only keychain entitlements");
    std::vector<uint8_t> der_before, der_after;
    check(read_file(p4_der, &der_before), "2c: read DER-only signed binary");
    check(adhoc_sign_file_info(p4_der.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: skip binary with DER-only keychain entitlements");
    check(read_file(p4_der, &der_after) && der_after == der_before,
          "2c: DER-only keychain binary bytes left untouched");
    unlink(p4_der.c_str());

    struct AdhocPlistVal* der_non_kc_ast = nullptr;
    check(adhoc_plist_parse_xml(reinterpret_cast<const uint8_t*>(kOtherXml), strlen(kOtherXml),
                                &der_non_kc_ast),
          "2c: parse kOtherXml for DER-only merge");
    adhoc_plist_sort(der_non_kc_ast);
    uint8_t *tmp_xml = nullptr, *only_other_der = nullptr;
    size_t tmp_xml_len = 0, only_other_der_len = 0;
    check(adhoc_plist_emit(der_non_kc_ast, &tmp_xml, &tmp_xml_len, &only_other_der,
                           &only_other_der_len),
          "2c: emit DER for non-keychain capabilities");
    std::string p4_der_merge = std::string(dir) + "/DerOnlyMerge";
    check(write_file(p4_der_merge, raw1.data(), raw1.size()),
          "2c: write MH_EXECUTE for DER-only merge");
    struct AdhocSignInfo der_non_kc_info = {"com.example.app", nullptr, nullptr, 0,
                                            only_other_der, only_other_der_len, false};
    check(adhoc_sign_file_info(p4_der_merge.c_str(), &der_non_kc_info) == ADHOC_SIGN_SIGNED,
          "2c: pre-sign with DER-only non-keychain entitlements");
    check(adhoc_sign_file_info(p4_der_merge.c_str(), &app_info) == ADHOC_SIGN_SIGNED,
          "2c: merge keychain entitlements into DER-only binary");
    std::vector<uint8_t> dm_after;
    struct AdhocPlistVal* app_dict3 = nullptr;
    check(adhoc_plist_parse_xml(xml, xml_len, &app_dict3), "2c: parse app_dict3");
    for (size_t i = 0; i < app_dict3->u.dict.count; ++i) {
      struct AdhocPlistVal* cl = adhoc_plist_clone(app_dict3->u.dict.entries[i].val);
      check(cl && adhoc_plist_dict_put(der_non_kc_ast, app_dict3->u.dict.entries[i].key, cl),
            "2c: merge der_non_kc_ast");
    }
    adhoc_plist_sort(der_non_kc_ast);
    uint8_t *dm_mx = nullptr, *dm_md = nullptr;
    size_t dm_mx_len = 0, dm_md_len = 0;
    check(adhoc_plist_emit(der_non_kc_ast, &dm_mx, &dm_mx_len, &dm_md, &dm_md_len),
          "2c: emit DER-only merged expected");
    check(read_file(p4_der_merge, &dm_after) &&
              verify_entitled_slice(dm_after.data(), dm_after.size(), "com.example.app",
                                    "IDROIDAPPS", dm_mx, dm_mx_len, dm_md, dm_md_len, 1),
          "2c: DER-only binary merged existing + keychain entitlements cleanly");
    adhoc_plist_free(der_non_kc_ast);
    adhoc_plist_free(app_dict3);
    free(tmp_xml);
    free(only_other_der);
    free(dm_mx);
    free(dm_md);
    free(orig_xml);
    free(orig_der);
    unlink(p4_der_merge.c_str());

    // 2c-7: Trailing non-zero bytes after LC_CODE_SIGNATURE (both inside and outside __LINKEDIT)
    //       must return ADHOC_SIGN_SKIPPED (never abort installation) and leave the binary untouched.
    std::string p5 = std::string(dir) + "/NonZeroTail";
    check(write_file(p5, raw1.data(), raw1.size()), "2c: write MH_EXECUTE for trailing-byte test");
    check(adhoc_sign_file(p5.c_str(), "com.example.app") == ADHOC_SIGN_SIGNED,
          "2c: sign for trailing-byte test");
    std::vector<uint8_t> raw_trail_bytes;
    check(read_file(p5, &raw_trail_bytes), "2c: read signed bytes for trailing-byte test");
    raw_trail_bytes.push_back(0xAA);
    // (a) Outside __LINKEDIT (file size > le_fileoff + le_filesize) -> ADHOC_SIGN_SKIPPED.
    check(write_file(p5, raw_trail_bytes.data(), raw_trail_bytes.size()),
          "2c: write binary with non-zero tail outside __LINKEDIT");
    check(adhoc_sign_file_info(p5.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: skip re-signing when trailing bytes sit outside __LINKEDIT");
    std::vector<uint8_t> out_le_after;
    check(read_file(p5, &out_le_after) && out_le_after == raw_trail_bytes,
          "2c: trailing-byte outside __LINKEDIT binary untouched");
    // (b) Inside __LINKEDIT (extend __LINKEDIT filesize/vmsize by 1 byte) -> ADHOC_SIGN_SKIPPED.
    std::vector<uint8_t> trail_bytes = raw_trail_bytes;
    for (size_t off = 32, i = 0, nc = adhoc_le32(&trail_bytes[16]); i < nc; ++i) {
      uint32_t cmd = adhoc_le32(&trail_bytes[off]);
      uint32_t csz = adhoc_le32(&trail_bytes[off + 4]);
      if (cmd == ADHOC_LC_SEGMENT_64 &&
          strncmp(reinterpret_cast<const char*>(&trail_bytes[off + 8]), "__LINKEDIT", 16) == 0) {
        uint64_t fsz = adhoc_le64(&trail_bytes[off + 48]) + 1u;
        adhoc_put_le64(&trail_bytes[off + 48], fsz);
        adhoc_put_le64(&trail_bytes[off + 32], adhoc_align_up(fsz, ADHOC_PAGE_SIZE));
        break;
      }
      off += csz;
    }
    check(write_file(p5, trail_bytes.data(), trail_bytes.size()),
          "2c: write binary with non-zero tail inside __LINKEDIT");
    check(adhoc_sign_file_info(p5.c_str(), &app_info) == ADHOC_SIGN_SKIPPED,
          "2c: skip re-signing when non-zero trailing bytes exist inside __LINKEDIT");
    std::vector<uint8_t> trail_after;
    check(read_file(p5, &trail_after) && trail_after == trail_bytes,
          "2c: non-zero trailing-byte inside __LINKEDIT binary untouched");
    unlink(p5.c_str());

    // 2c-6: FAT binary (x86_64 + already-signed-no-entitlements arm64) re-signs arm64 slice cleanly.
    std::string p6 = std::string(dir) + "/FatSignedNoEnts";
    auto x86 = make_macho(0x01000007u, ADHOC_MH_EXECUTE, 0x4000, 0x40);
    auto arm_raw = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_EXECUTE, 0x8000, 0x94);
    uint8_t* arm_presigned = nullptr;
    size_t arm_presigned_len = 0;
    check(adhoc_sign_buffer(arm_raw.data(), arm_raw.size(), nullptr, &arm_presigned,
                            &arm_presigned_len) == ADHOC_SIGN_SIGNED,
          "2c: pre-sign fat arm64 slice without entitlements");
    uint32_t off0 = 0x4000;
    uint32_t off1 = static_cast<uint32_t>(adhoc_align_up(off0 + x86.size(), 0x4000));
    std::vector<uint8_t> fat(off1 + arm_presigned_len, 0);
    adhoc_put_be32(&fat[0], ADHOC_FAT_MAGIC_BE);
    adhoc_put_be32(&fat[4], 2);
    adhoc_put_be32(&fat[8], 0x01000007u);
    adhoc_put_be32(&fat[12], 3);
    adhoc_put_be32(&fat[16], off0);
    adhoc_put_be32(&fat[20], static_cast<uint32_t>(x86.size()));
    adhoc_put_be32(&fat[24], 14);
    adhoc_put_be32(&fat[28], ADHOC_CPU_TYPE_ARM64);
    adhoc_put_be32(&fat[32], 0);
    adhoc_put_be32(&fat[36], off1);
    adhoc_put_be32(&fat[40], static_cast<uint32_t>(arm_presigned_len));
    adhoc_put_be32(&fat[44], 14);
    memcpy(&fat[off0], x86.data(), x86.size());
    memcpy(&fat[off1], arm_presigned, arm_presigned_len);
    free(arm_presigned);
    check(write_file(p6, fat.data(), fat.size()), "2c: write fat binary");
    check(adhoc_sign_file_info(p6.c_str(), &app_info) == ADHOC_SIGN_SIGNED,
          "2c: re-sign fat binary missing keychain entitlements");
    std::vector<uint8_t> fat_after;
    check(read_file(p6, &fat_after) && adhoc_be32(&fat_after[4]) == 2, "2c: read re-signed fat binary");
    uint32_t new_off0 = adhoc_be32(&fat_after[16]), new_sz0 = adhoc_be32(&fat_after[20]);
    uint32_t new_off1 = adhoc_be32(&fat_after[36]), new_sz1 = adhoc_be32(&fat_after[40]);
    check(new_sz0 == x86.size() && memcmp(&fat_after[new_off0], x86.data(), x86.size()) == 0,
          "2c: fat x86_64 slice untouched");
    check(verify_entitled_slice(&fat_after[new_off1], new_sz1, "com.example.app", "IDROIDAPPS", xml,
                                xml_len, der, der_len, 1),
          "2c: fat arm64 slice re-signed with XML+DER entitlements");
    unlink(p6.c_str());

    free(xml);
    free(der);
  }

  // 3. Thin unsigned arm64 MH_DYLIB + zero-sized LC_CODE_SIGNATURE placeholder
  {
    std::string p = std::string(dir) + "/Lib.dylib";
    auto raw = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_DYLIB, 0x4000, 0x80, true);
    check(write_file(p, raw.data(), raw.size()), "write MH_DYLIB with empty CS slot");
    check(adhoc_sign_file(p.c_str(), "org.example.lib") == ADHOC_SIGN_SIGNED,
          "sign MH_DYLIB reusing empty CS slot");
    std::vector<uint8_t> signed_bytes;
    check(read_file(p, &signed_bytes), "read signed MH_DYLIB");
    check(adhoc_le32(signed_bytes.data() + 16) == 4, "empty CS slot reused (ncmds unchanged)");
    check(verify_signed_slice(signed_bytes.data(), signed_bytes.size(), "org.example.lib", 0),
          "verify signed MH_DYLIB hashes & layout");
    unlink(p.c_str());
  }

  // 4. Multi-slice FAT binary (x86_64 + unsigned arm64)
  {
    std::string p = std::string(dir) + "/Universal";
    auto x86 = make_macho(0x01000007u, ADHOC_MH_DYLIB, 0x4000, 0x40);
    auto arm = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_DYLIB, 0x8000, 0x94);
    uint32_t off0 = 0x4000;
    uint32_t off1 = static_cast<uint32_t>(adhoc_align_up(off0 + x86.size(), 0x4000));
    std::vector<uint8_t> fat(off1 + arm.size(), 0);
    adhoc_put_be32(&fat[0], ADHOC_FAT_MAGIC_BE);
    adhoc_put_be32(&fat[4], 2);
    // arch 0: x86_64
    adhoc_put_be32(&fat[8], 0x01000007u);
    adhoc_put_be32(&fat[12], 3);
    adhoc_put_be32(&fat[16], off0);
    adhoc_put_be32(&fat[20], static_cast<uint32_t>(x86.size()));
    adhoc_put_be32(&fat[24], 14);
    // arch 1: arm64
    adhoc_put_be32(&fat[28], ADHOC_CPU_TYPE_ARM64);
    adhoc_put_be32(&fat[32], 0);
    adhoc_put_be32(&fat[36], off1);
    adhoc_put_be32(&fat[40], static_cast<uint32_t>(arm.size()));
    adhoc_put_be32(&fat[44], 14);
    memcpy(&fat[off0], x86.data(), x86.size());
    memcpy(&fat[off1], arm.data(), arm.size());

    check(write_file(p, fat.data(), fat.size()), "write universal FAT binary");
    check(adhoc_sign_file(p.c_str(), "com.example.fat") == ADHOC_SIGN_SIGNED, "sign universal FAT");
    std::vector<uint8_t> out;
    check(read_file(p, &out), "read signed FAT");
    check(out.size() > fat.size() && adhoc_be32(&out[0]) == ADHOC_FAT_MAGIC_BE && adhoc_be32(&out[4]) == 2,
          "FAT header valid");
    uint32_t o0 = adhoc_be32(&out[16]), s0 = adhoc_be32(&out[20]);
    uint32_t o1 = adhoc_be32(&out[36]), s1 = adhoc_be32(&out[40]);
    check(s0 == x86.size() && memcmp(&out[o0], x86.data(), x86.size()) == 0,
          "FAT x86_64 slice preserved verbatim");
    check((o1 & 0x3FFFu) == 0 && o1 + s1 <= out.size() &&
              verify_signed_slice(&out[o1], s1, "com.example.fat", 0),
          "FAT arm64 slice signed and verified");
    check(adhoc_sign_file(p.c_str(), "com.example.fat") == ADHOC_SIGN_SKIPPED,
          "idempotent re-sign skips signed FAT");
    unlink(p.c_str());
  }

  // 5. Edge cases: non-Mach-O, Java .class (0xCAFEBABE), MH_OBJECT, symlink, dirty pad, missing
  {
    std::string txt = std::string(dir) + "/plain.txt";
    const char* msg = "hello world, this is longer than 32 bytes for magic test";
    check(write_file(txt, reinterpret_cast<const uint8_t*>(msg), strlen(msg)), "write plain text");
    check(adhoc_sign_file(txt.c_str(), "plain") == ADHOC_SIGN_SKIPPED, "skip plain text");
    unlink(txt.c_str());

    std::string cls = std::string(dir) + "/Foo.class";
    std::vector<uint8_t> javacls(64, 0);
    adhoc_put_be32(&javacls[0], 0xCAFEBABEu);
    adhoc_put_be32(&javacls[4], 0x0000003Du);  // Java 17 class version (nfat=61 > 32)
    check(write_file(cls, javacls.data(), javacls.size()), "write Java class header");
    check(adhoc_sign_file(cls.c_str(), "Foo") == ADHOC_SIGN_SKIPPED, "skip Java .class 0xCAFEBABE");
    unlink(cls.c_str());

    std::string obj = std::string(dir) + "/file.o";
    auto obj_raw = make_macho(ADHOC_CPU_TYPE_ARM64, 1 /* MH_OBJECT */, 0x4000, 0x40);
    check(write_file(obj, obj_raw.data(), obj_raw.size()), "write MH_OBJECT");
    check(adhoc_sign_file(obj.c_str(), "file.o") == ADHOC_SIGN_SKIPPED, "skip MH_OBJECT");
    unlink(obj.c_str());

    std::string target = std::string(dir) + "/target_bin";
    std::string lnk = std::string(dir) + "/sym_bin";
    auto raw = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_DYLIB, 0x4000, 0x40);
    check(write_file(target, raw.data(), raw.size()), "write symlink target");
    check(symlink("target_bin", lnk.c_str()) == 0, "create symlink");
    check(adhoc_sign_file(lnk.c_str(), "sym") == ADHOC_SIGN_SKIPPED, "skip symlink");
    std::vector<uint8_t> after_sym;
    check(read_file(target, &after_sym) && after_sym == raw, "symlink target left untouched");
    unlink(lnk.c_str());
    unlink(target.c_str());

    std::string dirty = std::string(dir) + "/dirty_pad";
    auto dirty_raw = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_DYLIB, 0x4000, 0x40, false, true);
    check(write_file(dirty, dirty_raw.data(), dirty_raw.size()), "write dirty-padding Mach-O");
    check(adhoc_sign_file(dirty.c_str(), "dirty") == ADHOC_SIGN_ERROR,
          "error on non-zero header padding");
    std::vector<uint8_t> after_dirty;
    check(read_file(dirty, &after_dirty) && after_dirty == dirty_raw,
          "failed sign preserves original file");
    check(!has_sign_temp_files(dir), "no temp file left after error");
    unlink(dirty.c_str());

    check(adhoc_sign_file((std::string(dir) + "/missing").c_str(), "x") == ADHOC_SIGN_ERROR,
          "error on missing path");
  }

  // 6. Temp-file safety: existing sibling files/symlinks, mode preservation, mkstemp failure
  {
    auto raw = make_macho(ADHOC_CPU_TYPE_ARM64, ADHOC_MH_DYLIB, 0x4000, 0x60);
    const std::string keep_str = "pre-existing sibling bundle entry must stay intact";
    const std::vector<uint8_t> keep_bytes(keep_str.begin(), keep_str.end());

    // 6a. Pre-existing regular file named <binary>.idroid-sign + mode preservation
    std::string bin = std::string(dir) + "/Collide";
    std::string sib = bin + ".idroid-sign";
    check(write_file(bin, raw.data(), raw.size()) && chmod(bin.c_str(), 0751) == 0,
          "write binary with custom mode");
    check(write_file(sib, keep_bytes.data(), keep_bytes.size()), "write colliding sibling file");
    check(adhoc_sign_file(bin.c_str(), "com.example.collide") == ADHOC_SIGN_SIGNED,
          "sign binary beside existing .idroid-sign file");
    std::vector<uint8_t> signed_bin, after_sib;
    struct stat st;
    check(read_file(bin, &signed_bin) &&
              verify_signed_slice(signed_bin.data(), signed_bin.size(), "com.example.collide", 0),
          "signed colliding binary valid");
    check(lstat(bin.c_str(), &st) == 0 && (st.st_mode & 0777u) == 0751u,
          "signed binary preserved file mode");
    check(read_file(sib, &after_sib) && after_sib == keep_bytes,
          "pre-existing sibling .idroid-sign file untouched");
    check(!has_sign_temp_files(dir), "no temp file left after sibling-file sign");
    unlink(sib.c_str());
    unlink(bin.c_str());

    // 6b. Pre-existing symlink named <binary>.idroid-sign -> victim
    std::string bin2 = std::string(dir) + "/CollideSym";
    std::string victim = std::string(dir) + "/victim";
    std::string sib_lnk = bin2 + ".idroid-sign";
    check(write_file(bin2, raw.data(), raw.size()), "write binary beside sibling symlink");
    check(write_file(victim, keep_bytes.data(), keep_bytes.size()), "write symlink victim");
    check(symlink("victim", sib_lnk.c_str()) == 0, "create colliding sibling symlink");
    check(adhoc_sign_file(bin2.c_str(), "com.example.collidesym") == ADHOC_SIGN_SIGNED,
          "sign binary beside existing .idroid-sign symlink");
    std::vector<uint8_t> signed_bin2, after_victim;
    check(read_file(bin2, &signed_bin2) &&
              verify_signed_slice(signed_bin2.data(), signed_bin2.size(), "com.example.collidesym", 0),
          "signed binary beside symlink valid");
    check(lstat(sib_lnk.c_str(), &st) == 0 && S_ISLNK(st.st_mode),
          "pre-existing sibling symlink preserved");
    check(read_file(victim, &after_victim) && after_victim == keep_bytes,
          "sibling symlink target untouched");
    check(!has_sign_temp_files(dir), "no temp file left after sibling-symlink sign");
    unlink(sib_lnk.c_str());
    unlink(victim.c_str());
    unlink(bin2.c_str());

    // 6c. Temp file creation failure (read-only directory) preserves original and siblings
    if (geteuid() != 0) {
      std::string ro_dir = std::string(dir) + "/ro";
      std::string ro_bin = ro_dir + "/Blocked";
      std::string ro_sib = ro_bin + ".idroid-sign";
      check(mkdir(ro_dir.c_str(), 0755) == 0, "create read-only test subdir");
      check(write_file(ro_bin, raw.data(), raw.size()), "write binary in subdir");
      check(write_file(ro_sib, keep_bytes.data(), keep_bytes.size()), "write sibling in subdir");
      check(chmod(ro_dir.c_str(), 0555) == 0, "make subdir read-only");
      check(adhoc_sign_file(ro_bin.c_str(), "com.example.blocked") == ADHOC_SIGN_ERROR,
            "error when temp file cannot be created in read-only dir");
      chmod(ro_dir.c_str(), 0755);
      std::vector<uint8_t> after_ro_bin, after_ro_sib;
      check(read_file(ro_bin, &after_ro_bin) && after_ro_bin == raw,
            "read-only dir failure preserves original binary");
      check(read_file(ro_sib, &after_ro_sib) && after_ro_sib == keep_bytes,
            "read-only dir failure preserves sibling file");
      check(!has_sign_temp_files(ro_dir), "no temp file left in read-only dir");
      unlink(ro_sib.c_str());
      unlink(ro_bin.c_str());
      rmdir(ro_dir.c_str());
    }
  }

  rmdir(dir);

  if (failures) {
    fprintf(stderr, "signtest: %d failed\n", failures);
    return 1;
  }
  printf("signtest: all ok\n");
  return 0;
}
