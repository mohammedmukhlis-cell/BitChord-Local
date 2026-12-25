#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat <<'EOF'
Usage:
  smart-sync.sh --verify-invariants
  smart-sync.sh --sync <target_ref> [--force] [--conflict-file <path>]
EOF
}

check_contains() {
  local file="$1"
  local pattern="$2"
  local label="$3"
  if [ ! -f "$file" ]; then
    echo "FAIL [missing file]: $file ($label)" >&2
    return 1
  fi
  if ! grep -Fq "$pattern" "$file"; then
    echo "FAIL [missing invariant '$label']: expected '$pattern' in $file" >&2
    return 1
  fi
}

verify_invariants() {
  local failed=0

  # 1. Gradle flavor identity & ABI splits
  check_contains "app/build.gradle.kts" 'applicationId = "com.music.bitchord.local"' "prod applicationId" || failed=1
  check_contains "app/build.gradle.kts" 'resValue("string", "app_name", "BitChord Local")' "prod app_name" || failed=1
  check_contains "app/build.gradle.kts" 'BitChord-Local-' "prod UPDATE_APK_PREFIX" || failed=1
  check_contains "app/build.gradle.kts" 'isUniversalApk = true' "universal APK split" || failed=1
  check_contains "build.gradle.kts" 'findProperty("bitchordVersionCode")' "configurable versionCode default" || failed=1
  check_contains "wearos/build.gradle.kts" 'applicationId = "com.music.bitchord.local"' "Wear OS prod applicationId" || failed=1
  check_contains "wearos/build.gradle.kts" 'resValue("string", "app_name", "BitChord Local")' "Wear OS prod app_name" || failed=1
  check_contains "tv/build.gradle.kts" 'applicationId = "com.music.bitchord.local.tv"' "TV prod applicationId" || failed=1
  check_contains "tv/build.gradle.kts" 'BitChordTV-Local-' "TV prod UPDATE_APK_PREFIX" || failed=1

  # 2. Fork-owned offline/local engines
  local owned_files=(
    "app/src/main/java/com/music/bitchord/data/LocalSmartEngine.kt"
    "app/src/main/java/com/music/bitchord/data/LocalDailyMixStore.kt"
    "app/src/main/java/com/music/bitchord/data/LocalFavoritesStore.kt"
    "app/src/main/java/com/music/bitchord/data/LocalMusicHomeRepository.kt"
  )
  local f
  for f in "${owned_files[@]}"; do
    if [ ! -f "$f" ]; then
      echo "FAIL [missing fork-owned file]: $f" >&2
      failed=1
    fi
  done

  # 3. Core Local Mode hooks wired into shared files
  check_contains "app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt" "localModeEnabled" "AppSettings.localModeEnabled" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/playback/Autoplay.kt" "LocalSmartEngine.buildLocalAutoplayQueue" "Autoplay local queue hook" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/MainActivity.kt" "LocalSmartEngine.buildMoodQueue" "MainActivity local mood hook" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/data/lyrics/EmbeddedLyrics.kt" "audioSidecar" "EmbeddedLyrics .lrc sidecar support" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/data/stats/ListeningStats.kt" "allTrackEntriesSnapshot" "ListeningStats snapshot cache" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/playback/CrossfadeController.kt" "bitchord.durationMs" "CrossfadeController local duration extra" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/playback/CrossfadeController.kt" "aheadItem" "CrossfadeController local lookahead pre-analysis" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/data/LocalMediaRepository.kt" "local:artist:" "LocalMediaRepository offline artist IDs" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/data/LocalMediaRepository.kt" "genreOf" "LocalMediaRepository genre lookup" || failed=1
  check_contains "sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/screens/SearchScreen.kt" "local:artist:" "SearchScreen local artist routing" || failed=1
  check_contains "sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/screens/SearchScreen.kt" "local:album:" "SearchScreen local album routing" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/data/NormalizedTrackLookup.kt" "NormalizedTrackLookup" "normalized local track lookup" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/ui/MainViewModel.kt" "local:artist:" "MainViewModel offline artist page routing" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/ui/MainViewModel.kt" "SearchSource.LIBRARY" "MainViewModel local search default" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/data/AppUpdateChecker.kt" "mohammedmukhlis-cell/BitChord-Local" "AppUpdateChecker fork release repo" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/ui/screens/SettingsSheet.kt" "mohammedmukhlis-cell/BitChord-Local" "SettingsSheet fork GitHub link" || failed=1
  check_contains "app/src/main/java/com/music/bitchord/ui/screens/SettingsSheet.kt" "Local-Centric BitChord" "SettingsSheet local tagline" || failed=1

  if [ "$failed" -ne 0 ]; then
    echo "BitChord Local invariant verification FAILED." >&2
    return 1
  fi
  echo "BitChord Local invariant verification PASSED."
}

resolve_ref() {
  local ref="$1"
  git rev-parse --verify --quiet "refs/tags/${ref}^{commit}" && return 0
  git rev-parse --verify --quiet "refs/remotes/upstream/${ref}^{commit}" && return 0
  git rev-parse --verify --quiet "${ref}^{commit}" && return 0
  return 1
}

patch_gitignore() {
  if ! grep -Fxq "exported_data/" .gitignore; then
    if [ -s .gitignore ] && [ "$(tail -c 1 .gitignore | wc -l)" -eq 0 ]; then
      printf '\n' >> .gitignore
    fi
    printf 'exported_data/\n' >> .gitignore
  fi
}

patch_gradle_build() {
  python3 - <<'PY'
import re
from pathlib import Path

path = Path("app/build.gradle.kts")
text = path.read_text(encoding="utf-8")

def mask_non_code(src: str, mask_strings: bool = True) -> str:
    out = list(src)
    i = 0
    while i < len(src):
        if src.startswith("//", i):
            end = src.find("\n", i)
            end = len(src) if end < 0 else end
            for j in range(i, end):
                out[j] = " "
            i = end
        elif src.startswith("/*", i):
            start = i
            depth = 1
            i += 2
            while i < len(src) and depth:
                if src.startswith("/*", i):
                    depth += 1
                    i += 2
                elif src.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    i += 1
            for j in range(start, i):
                if src[j] != "\n":
                    out[j] = " "
        elif src.startswith('"""', i):
            start = i
            end = src.find('"""', i + 3)
            i = len(src) if end < 0 else end + 3
            for j in range(start, i):
                if src[j] != "\n":
                    out[j] = " "
        elif src[i] in ('"', "'"):
            quote = src[i]
            start = i
            i += 1
            while i < len(src):
                if src[i] == "\\":
                    i += 2
                elif src[i] == quote:
                    i += 1
                    break
                else:
                    i += 1
            if mask_strings:
                for j in range(start, min(i, len(src))):
                    if src[j] != "\n":
                        out[j] = " "
        else:
            i += 1
    return "".join(out)

def find_block_span(src: str, header_pattern: str, start_pos: int = 0):
    header_mask = mask_non_code(src, mask_strings=False)
    m = re.search(header_pattern, header_mask[start_pos:])
    if not m:
        return None
    open_brace = header_mask.find("{", start_pos + m.start())
    if open_brace == -1:
        return None
    masked = mask_non_code(src)
    depth = 0
    for idx in range(open_brace, len(masked)):
        ch = masked[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return (start_pos + m.start(), open_brace, idx)
    return None

# 1. Guarantee BitChord Local prod flavor identity inside productFlavors -> create("prod")
pf_span = find_block_span(text, r"\bproductFlavors\s*\{")
if not pf_span:
    raise SystemExit("ERROR: productFlavors block not found in app/build.gradle.kts")

prod_span = find_block_span(text, r'create\("prod"\)\s*\{', pf_span[1])
if not prod_span or prod_span[2] > pf_span[2]:
    raise SystemExit('ERROR: create("prod") block not found inside productFlavors')

line_start = text.rfind("\n", 0, prod_span[0]) + 1
indent = re.match(r"[ \t]*", text[line_start:prod_span[0]]).group(0)
inner_indent = indent + "    "
body = text[prod_span[1] + 1:prod_span[2]]

def upsert_statement(body: str, code_pattern: str, source_pattern: str, statement: str) -> str:
    lines = body.splitlines(keepends=True)
    masked_lines = mask_non_code(body).splitlines(keepends=True)
    indices = [
        i for i, line in enumerate(masked_lines)
        if re.search(code_pattern, line) and re.search(source_pattern, lines[i])
    ]
    if indices:
        first = indices[0]
        ending = "\n" if lines[first].endswith("\n") else ""
        leading = re.match(r"[ \t]*", lines[first]).group(0)
        lines[first] = f"{leading}{statement}{ending}"
        for index in reversed(indices[1:]):
            del lines[index]
        return "".join(lines)
    if body and not body.endswith("\n"):
        body += "\n"
    return body + f"{inner_indent}{statement}\n"

body = upsert_statement(
    body,
    r"\bapplicationId\s*=",
    r"\bapplicationId\s*=",
    'applicationId = "com.music.bitchord.local"',
)
body = upsert_statement(
    body,
    r"\bresValue\s*\(",
    r'\bresValue\s*\(\s*"string"\s*,\s*"app_name"\s*,',
    'resValue("string", "app_name", "BitChord Local")',
)
body = upsert_statement(
    body,
    r"\bbuildConfigField\s*\(",
    r'\bbuildConfigField\s*\(\s*"String"\s*,\s*"UPDATE_APK_PREFIX"\s*,',
    'buildConfigField("String", "UPDATE_APK_PREFIX", "\\"BitChord-Local-\\"")',
)
text = text[:prod_span[1] + 1] + body + text[prod_span[2]:]

# 2. Guarantee isUniversalApk = true inside splits -> abi
splits_span = find_block_span(text, r"\bsplits\s*\{")
if not splits_span:
    raise SystemExit("ERROR: splits block not found in app/build.gradle.kts")

abi_span = find_block_span(text, r"\babi\s*\{", splits_span[1])
if not abi_span or abi_span[2] > splits_span[2]:
    raise SystemExit("ERROR: abi block not found inside splits")

abi_body = text[abi_span[1] + 1:abi_span[2]]
if re.search(r"isUniversalApk\s*=", abi_body):
    abi_body_new = re.sub(r"isUniversalApk\s*=\s*(?:true|false)", "isUniversalApk = true", abi_body)
else:
    abi_line_start = text.rfind("\n", 0, abi_span[0]) + 1
    abi_indent_m = re.match(r"[ \t]*", text[abi_line_start:abi_span[0]])
    abi_indent = abi_indent_m.group(0) if abi_indent_m else "        "
    abi_body_new = abi_body.rstrip() + f"\n{abi_indent}    isUniversalApk = true\n{abi_indent}"

text = text[:abi_span[1] + 1] + abi_body_new + text[abi_span[2]:]
path.write_text(text, encoding="utf-8")
PY
}

patch_root_gradle_build() {
  python3 - <<'PY'
import re
from pathlib import Path

path = Path("build.gradle.kts")
text = path.read_text(encoding="utf-8")

def patch_default(source: str, name: str, parser: str) -> str:
    pattern = re.compile(rf'(?m)^([ \t]*extra\["{re.escape(name)}"\][ \t]*=[ \t]*)(.*?)([ \t]*)(?://.*)?$')
    match = pattern.search(source)
    if not match:
        raise SystemExit(f"ERROR: extra[{name!r}] assignment not found in build.gradle.kts")
    rhs = match.group(2).strip()
    if f'findProperty("{name}")' in rhs:
        return source
    replacement = match.group(1) + parser.format(rhs)
    return source[:match.start()] + replacement + source[match.end():]

text = patch_default(
    text,
    "bitchordVersionCode",
    'findProperty("bitchordVersionCode")?.toString()?.toIntOrNull() ?: {}',
)
text = patch_default(
    text,
    "bitchordVersionName",
    'findProperty("bitchordVersionName")?.toString() ?: {}',
)
path.write_text(text, encoding="utf-8")
PY
}

is_fork_owned_conflict() {
  local f="$1"
  case "$f" in
    README.md|\
    .github/workflows/*|\
    .github/scripts/*|\
    tv/build.gradle.kts|\
    wearos/build.gradle.kts|\
    sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/screens/SearchScreen.kt|\
    app/src/main/java/com/music/bitchord/data/NormalizedTrackLookup.kt|\
    app/src/main/java/com/music/bitchord/data/LocalSmartEngine.kt|\
    app/src/main/java/com/music/bitchord/data/LocalDailyMixStore.kt|\
    app/src/main/java/com/music/bitchord/data/LocalFavoritesStore.kt|\
    app/src/main/java/com/music/bitchord/data/LocalMusicHomeRepository.kt)
      return 0
      ;;
  esac
  return 1
}

is_upstream_owned_conflict() {
  local f="$1"
  case "$f" in
    MAINTAINERS.md|\
    SECURITY.md|\
    web/*|\
    backend/*|\
    docs/*|\
    native/*|\
    shared/*)
      return 0
      ;;
  esac
  return 1
}

run_sync() {
  local target_ref="$1"
  local force="${2:-false}"
  local conflict_file="${3:-}"

  local upstream_sha
  if ! upstream_sha="$(resolve_ref "$target_ref")"; then
    echo "ERROR: Could not resolve upstream ref '$target_ref'." >&2
    exit 1
  fi
  echo "Resolved '$target_ref' -> $upstream_sha"

  if git merge-base --is-ancestor "$upstream_sha" HEAD && [ "$force" != "true" ]; then
    echo "ALREADY_SYNCED=true"
    verify_invariants
    return 0
  fi

  local pre_merge_head
  pre_merge_head="$(git rev-parse HEAD)"

  local merge_rc=0
  git merge --no-commit --no-ff -X patience "$upstream_sha" || merge_rc=$?

  if [ "$merge_rc" -ne 0 ]; then
    local unmerged
    mapfile -t unmerged < <(git diff --name-only --diff-filter=U)
    if [ "${#unmerged[@]}" -eq 0 ]; then
      echo "ERROR: git merge failed unexpectedly without unmerged files." >&2
      git merge --abort >/dev/null 2>&1 || true
      exit 1
    fi

    local unresolved=()
    local f
    for f in "${unmerged[@]}"; do
      if is_fork_owned_conflict "$f"; then
        echo "Conflict auto-resolved (keep fork): $f"
        git checkout --ours -- "$f"
        git add "$f"
      elif is_upstream_owned_conflict "$f"; then
        if git cat-file -e "MERGE_HEAD:$f" 2>/dev/null; then
          echo "Conflict auto-resolved (take upstream): $f"
          git checkout --theirs -- "$f"
          git add "$f"
        else
          echo "Conflict auto-resolved (accept upstream deletion): $f"
          git rm -f -- "$f"
        fi
      elif [ "$f" = ".gitignore" ]; then
        echo "Conflict auto-resolved (take upstream + append exported_data/): $f"
        git checkout --theirs -- .gitignore
        patch_gitignore
        git add .gitignore
      elif [ "$f" = "app/build.gradle.kts" ]; then
        git checkout --theirs -- app/build.gradle.kts
        if patch_gradle_build; then
          echo "Conflict auto-resolved (take upstream + upsert prod identity & splits): $f"
          git add app/build.gradle.kts
        else
          echo "Conflict requires manual review (app/build.gradle.kts patcher failed): $f" >&2
          unresolved+=("$f")
        fi
      elif [ "$f" = "build.gradle.kts" ]; then
        git checkout --theirs -- build.gradle.kts
        if patch_root_gradle_build; then
          echo "Conflict auto-resolved (take upstream + preserve configurable version defaults): $f"
          git add build.gradle.kts
        else
          echo "Conflict requires manual review (root build.gradle.kts patcher failed): $f" >&2
          unresolved+=("$f")
        fi
      else
        echo "Conflict requires manual review: $f" >&2
        unresolved+=("$f")
      fi
    done

    if [ "${#unresolved[@]}" -gt 0 ]; then
      if [ -n "$conflict_file" ]; then
        printf '%s\n' "${unresolved[@]}" > "$conflict_file"
      fi
      git merge --abort
      echo "Aborted merge due to ${#unresolved[@]} unresolved conflict(s)." >&2
      exit 2
    fi
  fi

  if git rev-parse -q --verify MERGE_HEAD >/dev/null; then
    git commit --no-edit -m "Merge upstream ${target_ref} into BitChord Local"
  else
    echo "No new upstream changes to merge."
  fi

  if ! verify_invariants; then
    echo "Rolling back merge commit because BitChord Local invariants failed." >&2
    git reset --hard "$pre_merge_head"
    exit 1
  fi
}

if [ "$#" -lt 1 ]; then
  usage >&2
  exit 1
fi

case "$1" in
  --verify-invariants)
    verify_invariants
    ;;
  --sync)
    shift
    if [ "$#" -lt 1 ]; then
      usage >&2
      exit 1
    fi
    TARGET_REF="$1"
    shift
    FORCE="false"
    CONFLICT_FILE=""
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --force)
          FORCE="true"
          shift
          ;;
        --conflict-file)
          CONFLICT_FILE="${2:-}"
          if [ -z "$CONFLICT_FILE" ]; then
            echo "ERROR: --conflict-file requires a path" >&2
            exit 1
          fi
          shift 2
          ;;
        *)
          echo "Unknown option: $1" >&2
          usage >&2
          exit 1
          ;;
      esac
    done
    run_sync "$TARGET_REF" "$FORCE" "$CONFLICT_FILE"
    ;;
  *)
    usage >&2
    exit 1
    ;;
esac
