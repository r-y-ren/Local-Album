#!/bin/sh
# Zero-dependency BusyBox POSIX script to pack existing `.localalbum/thumbs/{faces,grid}/`
# into immutable LSM `.tpack` + `.tidx` segments + `manifest.json` directly on OpenWrt/Linux.
#
# Uses 1-pass top-level-bucket (`00`..`ff`) streaming so each exFAT directory cluster
# and thumbnail payload is read while hot in the kernel page cache.
#
# Uses ONLY: sh, awk, wc, cat, sort, tr, xargs, sha256sum, find, ls, mktemp, date, mv, rm, mkdir.
# Does NOT require python3, stat, zip, or jq.
#
# Usage:
#   sh openwrt_pack_thumbs.sh <library_root> [--target-mb 32] [--prune-loose]

set -eu

if [ $# -lt 1 ]; then
    echo "Usage: sh $0 <library_root> [--target-mb 32] [--prune-loose]" >&2
    exit 2
fi

LIB_ROOT="$1"
shift
TARGET_MB=32
PRUNE_LOOSE=0

while [ $# -gt 0 ]; do
    case "$1" in
        --target-mb)
            if [ $# -lt 2 ]; then
                echo "Error: --target-mb requires a value" >&2
                exit 2
            fi
            TARGET_MB="$2"
            shift 2
            ;;
        --prune-loose)
            PRUNE_LOOSE=1
            shift
            ;;
        *)
            echo "Error: Unknown argument: $1" >&2
            exit 2
            ;;
    esac
done

case "$TARGET_MB" in
    ''|*[!0-9]*)
        echo "Error: --target-mb must be a positive integer" >&2
        exit 2
        ;;
esac
if [ "$TARGET_MB" -lt 1 ]; then
    echo "Error: --target-mb must be >= 1" >&2
    exit 2
fi

if [ ! -d "$LIB_ROOT" ]; then
    echo "Error: Library root directory does not exist: $LIB_ROOT" >&2
    exit 1
fi
LIB_ROOT=$(cd "$LIB_ROOT" && pwd)

META_DIR="$LIB_ROOT/.localalbum"
LIB_JSON="$META_DIR/library.json"
MANIFEST_CURRENT="$META_DIR/snapshots/manifest.current.json"
THUMBS_DIR="$META_DIR/thumbs"
PACKS_DIR="$THUMBS_DIR/packs"

if [ ! -f "$LIB_JSON" ]; then
    echo "Error: Not a portable library (missing $LIB_JSON)" >&2
    exit 1
fi

extract_json_string() {
    awk -v k="$1" '
    {
        pat = "\"" k "\"[ \t]*:[ \t]*\"[^\"]*\""
        if (match($0, pat)) {
            s = substr($0, RSTART, RLENGTH)
            sub(/^"[^"]+"[ \t]*:[ \t]*"/, "", s)
            sub(/"$/, "", s)
            print s
            exit
        }
    }' "$2"
}

LIBRARY_ID=$(extract_json_string "libraryId" "$LIB_JSON")
if [ -z "$LIBRARY_ID" ]; then
    echo "Error: Unable to extract libraryId from $LIB_JSON" >&2
    exit 1
fi

START_SEC=$(date +%s 2>/dev/null || echo 0)
NOW_MS="${START_SEC}000"
WORK_DIR=$(mktemp -d "${TMPDIR:-/tmp}/la_pack.XXXXXX")
TAB=$(printf '\t')

cleanup() {
    rm -rf "$WORK_DIR"
    rm -f "$PACKS_DIR"/.tmp_*
}
trap cleanup EXIT INT TERM

mkdir -p "$PACKS_DIR"
rm -f "$PACKS_DIR"/.tmp_*

# 1. Fast parallel extraction of mediaKey<TAB>capturedAtMs from media*.ndjson shards.
# Uses awk index()/substr() (no regex match() on long lines) and keeps timestamps as pure
# digit strings so BusyBox awk never formats 13-digit epochs in scientific notation.
TS_MAP="$WORK_DIR/ts_map.tsv"
: > "$TS_MAP"
if [ -f "$MANIFEST_CURRENT" ]; then
    awk '
    {
        line = $0
        while (match(line, /"relPath"[ \t]*:[ \t]*"[^"]*\/media(_[0-9]+)?\.ndjson"/)) {
            seg = substr(line, RSTART, RLENGTH)
            line = substr(line, RSTART + RLENGTH)
            sub(/^"relPath"[ \t]*:[ \t]*"/, "", seg)
            sub(/"$/, "", seg)
            print seg
        }
    }' "$MANIFEST_CURRENT" > "$WORK_DIR/media_shards.txt"

    if [ -s "$WORK_DIR/media_shards.txt" ]; then
        echo "Extracting media timestamps from snapshot shards ..."
        shard_idx=0
        running_jobs=0
        while IFS= read -r rel_shard; do
            shard_path="$LIB_ROOT/$rel_shard"
            [ -f "$shard_path" ] || continue
            shard_idx=$((shard_idx + 1))
            part_out="$WORK_DIR/ts_part_${shard_idx}.tsv"
            awk '
            function extract_quoted(line, field,    pos, rest, qpos) {
                pos = index(line, "\"" field "\"")
                if (!pos) return ""
                rest = substr(line, pos + length(field) + 2)
                sub(/^[ \t]*:[ \t]*"/, "", rest)
                qpos = index(rest, "\"")
                if (!qpos) return ""
                return substr(rest, 1, qpos - 1)
            }
            function extract_uint_str(line, field,    pos, rest) {
                pos = index(line, "\"" field "\"")
                if (!pos) return "0"
                rest = substr(line, pos + length(field) + 2)
                sub(/^[ \t]*:[ \t]*/, "", rest)
                sub(/[^0-9].*/, "", rest)
                if (rest == "") return "0"
                sub(/^0+/, "", rest)
                if (rest == "") return "0"
                return rest
            }
            function pad20(s) {
                while (length(s) < 20) s = "0" s
                return s
            }
            {
                mk = tolower(extract_quoted($0, "mediaKey"))
                if (mk == "" || mk !~ /^[0-9a-f]+$/ || length(mk) < 4) next
                ts = extract_uint_str($0, "capturedAtMs")
                if (ts == "0") ts = extract_uint_str($0, "modifiedAtMs")
                print mk "\t" pad20(ts) "\t" ts
            }' "$shard_path" > "$part_out" &
            running_jobs=$((running_jobs + 1))
            if [ "$running_jobs" -ge 4 ]; then
                wait
                running_jobs=0
            fi
        done < "$WORK_DIR/media_shards.txt"
        wait

        ts_raw="$WORK_DIR/ts_raw.tsv"
        : > "$ts_raw"
        for pf in "$WORK_DIR"/ts_part_*.tsv; do
            [ -f "$pf" ] || continue
            cat "$pf" >> "$ts_raw"
            rm -f "$pf"
        done

        if [ -s "$ts_raw" ]; then
            # Deduplicate by mediaKey keeping the largest capturedAtMs/modifiedAtMs.
            # Uses plain `sort -r` (no -t/-k) for stripped OpenWrt BusyBox sort compatibility.
            sort -r "$ts_raw" | awk -F '\t' '
            $1 != prev {
                print $1 "\t" $3
                prev = $1
            }' > "$TS_MAP"
        fi
        rm -f "$ts_raw"
        ts_count=$(wc -l < "$TS_MAP" | tr -d ' \t\r\n')
        echo "  extracted $ts_count media timestamp entries ($(( $(date +%s 2>/dev/null || echo "$START_SEC") - START_SEC ))s)"
    fi
fi

TARGET_BYTES=$((TARGET_MB * 1024 * 1024))
TS_STAMP=$(date +%Y%m%d%H%M%S 2>/dev/null || echo "$START_SEC")
PACK_VERSION="p_${NOW_MS}_0001"
ALL_LOOSE_LIST="$WORK_DIR/all_loose.txt"
: > "$ALL_LOOSE_LIST"
KEEP_LIST="$WORK_DIR/keep_files.txt"
: > "$KEEP_LIST"
GRID_MANIFEST_ENTRIES="$WORK_DIR/grid_manifest_entries.json"
: > "$GRID_MANIFEST_ENTRIES"
FACES_MANIFEST_ENTRIES="$WORK_DIR/faces_manifest_entries.json"
: > "$FACES_MANIFEST_ENTRIES"

TOTAL_PACKS=0
TOTAL_ENTRIES=0
TOTAL_BYTES=0
GRID_FIRST=1
FACES_FIRST=1

# Helper: scan one directory (or direct *.webp files) via find -exec ls -ln {} +
# Outputs: key<TAB>size<TAB>path
scan_bucket_ls() {
    scan_target="$1"
    kind_prefix="$2"
    scan_depth_args="$3"
    # shellcheck disable=SC2086
    find "$scan_target" $scan_depth_args -type f -name '*.webp' -exec ls -ln {} + 2>/dev/null | \
        awk -v prefix="$kind_prefix" '
        {
            if (NF < 7) next
            sz = $5
            if (sz !~ /^[0-9]+$/ || sz == "0") next
            idx = index($0, prefix)
            if (idx == 0) next
            fpath = substr($0, idx)
            n = split(fpath, parts, "/")
            fname = parts[n]
            key = tolower(fname)
            sub(/\.webp$/, "", key)
            if (key !~ /^[0-9a-f]+$/ || length(key) < 4) next
            print key "\t" sz "\t" fpath
        }'
}

list_buckets() {
    kind_dir="$1"
    out_file="$2"
    : > "$out_file"
    [ -d "$kind_dir" ] || return 0
    for entry in "$kind_dir"/*; do
        [ -d "$entry" ] || continue
        basename "$entry"
    done | sort > "$out_file"
}

write_manifest_file() {
    out_manifest="$1"
    include_faces="$2"
    include_grid="$3"
    tmp_manifest="$PACKS_DIR/.tmp_manifest.json"
    printf '{"formatVersion":1,"libraryId":"%s","packVersion":"%s","createdAtMs":%s,"packs":[' \
        "$LIBRARY_ID" "$PACK_VERSION" "$NOW_MS" > "$tmp_manifest"
    wrote_any=0
    if [ "$include_faces" -eq 1 ] && [ -s "$FACES_MANIFEST_ENTRIES" ]; then
        cat "$FACES_MANIFEST_ENTRIES" >> "$tmp_manifest"
        wrote_any=1
    fi
    if [ "$include_grid" -eq 1 ] && [ -s "$GRID_MANIFEST_ENTRIES" ]; then
        if [ "$wrote_any" -eq 1 ]; then
            printf ',' >> "$tmp_manifest"
        fi
        cat "$GRID_MANIFEST_ENTRIES" >> "$tmp_manifest"
    fi
    printf ']}\n' >> "$tmp_manifest"
    mv -f "$tmp_manifest" "$out_manifest"
}

append_files_nul() {
    list_file="$1"
    dest_file="$2"
    [ -s "$list_file" ] || return 0
    tr '\n' '\0' < "$list_file" | xargs -0 cat >> "$dest_file"
}

# 2. 1-pass bucket-by-bucket streaming for `grid` (newest-first across packs + within .tidx)
process_grid() {
    kind_dir="$THUMBS_DIR/grid"
    [ -d "$kind_dir" ] || return 0
    kind_prefix="${kind_dir}/"

    buckets_file="$WORK_DIR/grid_buckets.txt"
    list_buckets "$kind_dir" "$buckets_file"

    has_stray=0
    for f in "$kind_dir"/*.webp; do
        if [ -f "$f" ]; then
            has_stray=1
            break
        fi
    done

    if [ ! -s "$buckets_file" ] && [ "$has_stray" -eq 0 ]; then
        return 0
    fi

    echo "Streaming grid thumbnails under $kind_dir ..."
    grid_start_sec=$(date +%s 2>/dev/null || echo "$START_SEC")
    total_buckets=$(wc -l < "$buckets_file" | tr -d ' \t\r\n')

    # Pre-scan first non-empty bucket to estimate average WebP size (reused below, zero wasted I/O).
    cached_b1=""
    cached_tsv="$WORK_DIR/grid_first_bucket.tsv"
    : > "$cached_tsv"
    avg_bytes=20480

    if [ -s "$buckets_file" ]; then
        while IFS= read -r b1; do
            scan_bucket_ls "$kind_dir/$b1" "$kind_prefix" "" > "$cached_tsv"
            if [ -s "$cached_tsv" ]; then
                cached_b1="$b1"
                avg_bytes=$(awk -F '\t' '{ s += $2; c++ } END { if (c > 0) printf "%.0f", s / c; else print 20480 }' "$cached_tsv")
                break
            fi
        done < "$buckets_file"
    elif [ "$has_stray" -eq 1 ]; then
        scan_bucket_ls "$kind_dir" "$kind_prefix" "-maxdepth 1" > "$cached_tsv"
        if [ -s "$cached_tsv" ]; then
            avg_bytes=$(awk -F '\t' '{ s += $2; c++ } END { if (c > 0) printf "%.0f", s / c; else print 20480 }' "$cached_tsv")
        fi
    fi

    if [ "$avg_bytes" -lt 4096 ]; then
        avg_bytes=4096
    elif [ "$avg_bytes" -gt 262144 ]; then
        avg_bytes=262144
    fi
    entries_per_bucket=$(awk -v target="$TARGET_BYTES" -v avg="$avg_bytes" 'BEGIN { n = int((target * 0.90) / avg); if (n < 1) n = 1; print n }')
    echo "  estimated avg grid thumb=${avg_bytes}B -> ~${entries_per_bucket} entries/bucket"

    # Build per-b1 bucket assignment files (closing each file on b1 change -> 1 open fd).
    assign_dir="$WORK_DIR/grid_assign"
    mkdir -p "$assign_dir"
    overflow_bucket=1
    if [ -s "$TS_MAP" ]; then
        ranked="$WORK_DIR/grid_ranked.tsv"
        # Use 9-complement 20-digit timestamp prefix + plain `sort` (no -t/-k) for exact ts DESC, key ASC
        # on stripped OpenWrt BusyBox sort builds lacking CONFIG_FEATURE_SORT_BIG.
        awk -F '\t' '
            function inv_pad20(s,    p, out, i, c) {
                p = s
                while (length(p) < 20) p = "0" p
                out = ""
                for (i = 1; i <= length(p); i++) {
                    c = substr(p, i, 1) + 0
                    out = out (9 - c)
                }
                return out
            }
            {
                print inv_pad20($2) "\t" $1 "\t" $2
            }' "$TS_MAP" | sort | \
            awk -F '\t' -v epb="$entries_per_bucket" '
            {
                rank++
                b = int((rank - 1) / epb) + 1
                print $2 "\t" b "\t" $3
            }' > "$ranked"
        max_b=$(awk -F '\t' 'END { if (NR > 0) print $2; else print 0 }' "$ranked")
        overflow_bucket=$((max_b + 1))

        sort "$ranked" | \
            awk -F '\t' -v outdir="$assign_dir" '
            {
                b1 = substr($1, 1, 2)
                out = outdir "/" b1 ".tsv"
                if (out != prev_out) {
                    if (prev_out != "") close(prev_out)
                    prev_out = out
                }
                print $0 >> out
            }
            END {
                if (prev_out != "") close(prev_out)
            }'
        rm -f "$ranked"
    fi

    tidx_grid_dir="$WORK_DIR/tidx_grid"
    b_slots_dir="$WORK_DIR/grid_b_slots"
    mkdir -p "$tidx_grid_dir" "$b_slots_dir"
    grid_state="$WORK_DIR/grid_state.tsv"
    : > "$grid_state"
    grid_files_seen=0
    bucket_idx_counter=0

    process_one_grid_listing() {
        b_label="$1"
        listing_tsv="$2"
        [ -s "$listing_tsv" ] || return 0
        sorted_listing_tsv="$WORK_DIR/grid_listing_sorted.tsv"
        sort "$listing_tsv" > "$sorted_listing_tsv"
        listing_tsv="$sorted_listing_tsv"

        assign_file="$assign_dir/${b_label}.tsv"
        cur_slot_paths="$WORK_DIR/cur_slot_paths.tsv"
        cur_slot_idx="$WORK_DIR/cur_slot_idx.tsv"
        next_state="$WORK_DIR/grid_state.next"
        : > "$cur_slot_paths"
        : > "$cur_slot_idx"

        if [ -f "$assign_file" ]; then
            has_assign=1
        else
            has_assign=0
            assign_file="/dev/null"
        fi

        awk -F '\t' \
            -v target="$TARGET_BYTES" \
            -v overflow="$overflow_bucket" \
            -v has_assign="$has_assign" \
            -v assign_f="$assign_file" \
            -v state_f="$grid_state" \
            -v paths_out="$cur_slot_paths" \
            -v idx_out="$cur_slot_idx" \
            -v state_out="$next_state" \
            -v all_loose="$ALL_LOOSE_LIST" \
            '
            BEGIN {
                if (has_assign == 1) {
                    while ((getline line < assign_f) > 0) {
                        split(line, a, "\t")
                        key_bucket[a[1]] = a[2] + 0
                        key_ts[a[1]] = a[3]
                    }
                    close(assign_f)
                }
                while ((getline line < state_f) > 0) {
                    split(line, s, "\t")
                    b = s[1] + 0
                    st_sub[b] = s[2] + 0
                    st_off[b] = s[3] + 0
                    st_cnt[b] = s[4] + 0
                    st_seen[b] = 1
                }
                close(state_f)
            }
            {
                key = $1
                sz = $2 + 0
                fpath = $3
                if (sz <= 0) next
                if (key in key_bucket) {
                    b = key_bucket[key]
                    ts = key_ts[key]
                } else {
                    b = overflow + 0
                    ts = "0"
                }
                if (!(b in st_seen)) {
                    st_seen[b] = 1
                    st_sub[b] = 1
                    st_off[b] = 8
                    st_cnt[b] = 0
                }
                if (st_cnt[b] > 0 && (st_off[b] + sz) > target) {
                    st_sub[b]++
                    st_off[b] = 8
                    st_cnt[b] = 0
                }
                slot = sprintf("%06d_%04d", b, st_sub[b])
                offset = st_off[b]
                st_off[b] += sz
                st_cnt[b]++
                seq++
                printf "%s\t%08d\t%s\n", slot, seq, fpath >> paths_out
                print slot "\t" ts "\t" key "\t" offset "\t" sz >> idx_out
                if (all_loose != "") print fpath >> all_loose
            }
            END {
                for (b in st_seen) {
                    print b "\t" st_sub[b] "\t" st_off[b] "\t" st_cnt[b] > state_out
                }
            }' "$listing_tsv"
        mv -f "$next_state" "$grid_state"
        rm -f "$assign_file" 2>/dev/null || true

        b_cnt=$(wc -l < "$listing_tsv" | tr -d ' \t\r\n')
        grid_files_seen=$((grid_files_seen + b_cnt))

        # Split current bucket's paths by slot, preserving the exact offset sequence via %08d seq.
        rm -f "$b_slots_dir"/*
        if [ -s "$cur_slot_paths" ]; then
            sort "$cur_slot_paths" | \
                awk -F '\t' -v outdir="$b_slots_dir" '
                {
                    if ($1 != prev) {
                        if (prev != "") close(out)
                        prev = $1
                        out = outdir "/" prev ".files"
                        print prev >> (outdir "/slots.txt")
                    }
                    print $3 >> out
                }
                END {
                    if (prev != "") close(out)
                }'

            while IFS= read -r slot; do
                tmp_pack="$PACKS_DIR/.tmp_grid_${slot}.tpack"
                if [ ! -f "$tmp_pack" ]; then
                    printf 'LATP0001' > "$tmp_pack"
                fi
                append_files_nul "$b_slots_dir/${slot}.files" "$tmp_pack"
                rm -f "$b_slots_dir/${slot}.files"
            done < "$b_slots_dir/slots.txt"
        fi
        rm -f "$b_slots_dir/slots.txt" "$cur_slot_paths"

        # Append index rows per slot (1 open fd at a time).
        if [ -s "$cur_slot_idx" ]; then
            sort "$cur_slot_idx" | \
                awk -F '\t' -v outdir="$tidx_grid_dir" '
                {
                    if ($1 != prev) {
                        if (prev != "") close(out)
                        prev = $1
                        out = outdir "/" prev ".raw"
                    }
                    print $2 "\t" $3 "\t" $4 "\t" $5 >> out
                }
                END {
                    if (prev != "") close(out)
                }'
        fi
        rm -f "$cur_slot_idx"
    }

    if [ -s "$buckets_file" ]; then
        cur_tsv="$WORK_DIR/grid_cur_bucket.tsv"
        while IFS= read -r b1; do
            bucket_idx_counter=$((bucket_idx_counter + 1))
            if [ "$b1" = "$cached_b1" ]; then
                process_one_grid_listing "$b1" "$cached_tsv"
                rm -f "$cached_tsv"
            else
                scan_bucket_ls "$kind_dir/$b1" "$kind_prefix" "" > "$cur_tsv"
                process_one_grid_listing "$b1" "$cur_tsv"
                rm -f "$cur_tsv"
            fi
            if [ $((bucket_idx_counter % 16)) -eq 0 ] || [ "$bucket_idx_counter" -eq "$total_buckets" ]; then
                now_sec=$(date +%s 2>/dev/null || echo "$grid_start_sec")
                echo "  [grid ${bucket_idx_counter}/${total_buckets}] files=${grid_files_seen} elapsed=$((now_sec - grid_start_sec))s"
            fi
        done < "$buckets_file"
    fi

    if [ "$has_stray" -eq 1 ]; then
        if [ -s "$cached_tsv" ] && [ -z "$cached_b1" ]; then
            process_one_grid_listing "__stray__" "$cached_tsv"
            rm -f "$cached_tsv"
        else
            stray_tsv="$WORK_DIR/grid_stray.tsv"
            scan_bucket_ls "$kind_dir" "$kind_prefix" "-maxdepth 1" > "$stray_tsv"
            process_one_grid_listing "__stray__" "$stray_tsv"
            rm -f "$stray_tsv"
        fi
    fi

    rm -rf "$assign_dir" "$b_slots_dir" "$grid_state"

    # Finalize grid slots in slot ASC order (newest-to-oldest).
    grid_slots_list="$WORK_DIR/grid_slots_all.txt"
    : > "$grid_slots_list"
    for rf in "$tidx_grid_dir"/*.raw; do
        [ -f "$rf" ] || continue
        basename "$rf" .raw
    done | sort > "$grid_slots_list"

    grid_seq=0
    while IFS= read -r slot; do
        raw_idx="$tidx_grid_dir/${slot}.raw"
        tmp_pack="$PACKS_DIR/.tmp_grid_${slot}.tpack"
        [ -s "$raw_idx" ] || continue
        [ -f "$tmp_pack" ] || continue

        grid_seq=$((grid_seq + 1))
        pack_id=$(printf "grid_l1_%s_%04d" "$TS_STAMP" "$grid_seq")
        tmp_idx="$PACKS_DIR/.tmp_${pack_id}.tidx"
        final_pack="$PACKS_DIR/${pack_id}.tpack"
        final_idx="$PACKS_DIR/${pack_id}.tidx"

        stats_line=$(awk -F '\t' '
        function ts_gt(a, b) {
            if (length(a) != length(b)) return length(a) > length(b)
            return a > b
        }
        BEGIN { sum = 8; cnt = 0; max_ts = "0" }
        {
            sum += $4 + 0
            cnt++
            if (ts_gt($1, max_ts)) max_ts = $1
        }
        END {
            printf "%.0f\t%d\t%s\n", sum, cnt, max_ts
        }' "$raw_idx")

        expected_bytes=$(echo "$stats_line" | awk -F '\t' '{print $1}')
        entry_count=$(echo "$stats_line" | awk -F '\t' '{print $2}')
        newest_ts=$(echo "$stats_line" | awk -F '\t' '{print $3}')

        actual_bytes=$(wc -c < "$tmp_pack" | tr -d ' \t\r\n')
        if [ "$actual_bytes" != "$expected_bytes" ]; then
            echo "Error: Size mismatch for $pack_id (expected=$expected_bytes actual=$actual_bytes)" >&2
            exit 1
        fi

        printf '# LATI 1\n' > "$tmp_idx"
        awk -F '\t' '
            function inv_pad20(s,    p, out, i, c) {
                p = s
                while (length(p) < 20) p = "0" p
                out = ""
                for (i = 1; i <= length(p); i++) {
                    c = substr(p, i, 1) + 0
                    out = out (9 - c)
                }
                return out
            }
            {
                print inv_pad20($1) "\t" $2 "\t" $3 "\t" $4
            }' "$raw_idx" | sort | awk -F '\t' '{ print $2 "\t" $3 "\t" $4 }' >> "$tmp_idx"
        rm -f "$raw_idx"

        idx_bytes=$(wc -c < "$tmp_idx" | tr -d ' \t\r\n')
        pack_sha=$(sha256sum "$tmp_pack" | awk '{print tolower($1)}')
        idx_sha=$(sha256sum "$tmp_idx" | awk '{print tolower($1)}')

        mv -f "$tmp_pack" "$final_pack"
        mv -f "$tmp_idx" "$final_idx"

        echo "${pack_id}.tpack" >> "$KEEP_LIST"
        echo "${pack_id}.tidx" >> "$KEEP_LIST"

        if [ "$GRID_FIRST" -eq 1 ]; then
            GRID_FIRST=0
        else
            printf ',' >> "$GRID_MANIFEST_ENTRIES"
        fi
        printf '{"packId":"%s","kind":"grid","packRelPath":".localalbum/thumbs/packs/%s.tpack","packSha256":"%s","packBytes":%s,"idxRelPath":".localalbum/thumbs/packs/%s.tidx","idxSha256":"%s","idxBytes":%s,"entryCount":%s,"newestCapturedAtMs":%s}' \
            "$pack_id" "$pack_id" "$pack_sha" "$actual_bytes" "$pack_id" "$idx_sha" "$idx_bytes" "$entry_count" "$newest_ts" \
            >> "$GRID_MANIFEST_ENTRIES"

        TOTAL_PACKS=$((TOTAL_PACKS + 1))
        TOTAL_ENTRIES=$((TOTAL_ENTRIES + entry_count))
        TOTAL_BYTES=$((TOTAL_BYTES + actual_bytes))
        echo "  packed $pack_id (grid): $entry_count entries, $((actual_bytes / 1024 / 1024)) MiB"
    done < "$grid_slots_list"

    rm -rf "$tidx_grid_dir" "$grid_slots_list"
}

# 3. 1-pass bucket-by-bucket streaming for `faces`
process_faces() {
    kind_dir="$THUMBS_DIR/faces"
    [ -d "$kind_dir" ] || return 0
    kind_prefix="${kind_dir}/"

    buckets_file="$WORK_DIR/faces_buckets.txt"
    list_buckets "$kind_dir" "$buckets_file"

    has_stray=0
    for f in "$kind_dir"/*.webp; do
        if [ -f "$f" ]; then
            has_stray=1
            break
        fi
    done

    if [ ! -s "$buckets_file" ] && [ "$has_stray" -eq 0 ]; then
        return 0
    fi

    echo "Streaming faces thumbnails under $kind_dir ..."
    faces_start_sec=$(date +%s 2>/dev/null || echo "$START_SEC")
    total_buckets=$(wc -l < "$buckets_file" | tr -d ' \t\r\n')

    faces_seq=0
    cur_pack_id=""
    cur_tmp_pack=""
    cur_raw_idx=""
    cur_offset=8
    cur_count=0
    faces_files_seen=0
    bucket_idx_counter=0

    start_faces_pack() {
        faces_seq=$((faces_seq + 1))
        cur_pack_id=$(printf "faces_l1_%s_%04d" "$TS_STAMP" "$faces_seq")
        cur_tmp_pack="$PACKS_DIR/.tmp_${cur_pack_id}.tpack"
        cur_raw_idx="$WORK_DIR/${cur_pack_id}.raw"
        printf 'LATP0001' > "$cur_tmp_pack"
        : > "$cur_raw_idx"
        cur_offset=8
        cur_count=0
    }

    finalize_faces_pack() {
        [ "$cur_count" -gt 0 ] || return 0
        expected_bytes="$cur_offset"
        actual_bytes=$(wc -c < "$cur_tmp_pack" | tr -d ' \t\r\n')
        if [ "$actual_bytes" != "$expected_bytes" ]; then
            echo "Error: Size mismatch for $cur_pack_id (expected=$expected_bytes actual=$actual_bytes)" >&2
            exit 1
        fi
        tmp_idx="$PACKS_DIR/.tmp_${cur_pack_id}.tidx"
        final_pack="$PACKS_DIR/${cur_pack_id}.tpack"
        final_idx="$PACKS_DIR/${cur_pack_id}.tidx"

        printf '# LATI 1\n' > "$tmp_idx"
        sort "$cur_raw_idx" >> "$tmp_idx"
        rm -f "$cur_raw_idx"

        idx_bytes=$(wc -c < "$tmp_idx" | tr -d ' \t\r\n')
        pack_sha=$(sha256sum "$cur_tmp_pack" | awk '{print tolower($1)}')
        idx_sha=$(sha256sum "$tmp_idx" | awk '{print tolower($1)}')

        mv -f "$cur_tmp_pack" "$final_pack"
        mv -f "$tmp_idx" "$final_idx"

        echo "${cur_pack_id}.tpack" >> "$KEEP_LIST"
        echo "${cur_pack_id}.tidx" >> "$KEEP_LIST"

        if [ "$FACES_FIRST" -eq 1 ]; then
            FACES_FIRST=0
        else
            printf ',' >> "$FACES_MANIFEST_ENTRIES"
        fi
        printf '{"packId":"%s","kind":"faces","packRelPath":".localalbum/thumbs/packs/%s.tpack","packSha256":"%s","packBytes":%s,"idxRelPath":".localalbum/thumbs/packs/%s.tidx","idxSha256":"%s","idxBytes":%s,"entryCount":%s,"newestCapturedAtMs":0}' \
            "$cur_pack_id" "$cur_pack_id" "$pack_sha" "$actual_bytes" "$cur_pack_id" "$idx_sha" "$idx_bytes" "$cur_count" \
            >> "$FACES_MANIFEST_ENTRIES"

        TOTAL_PACKS=$((TOTAL_PACKS + 1))
        TOTAL_ENTRIES=$((TOTAL_ENTRIES + cur_count))
        TOTAL_BYTES=$((TOTAL_BYTES + actual_bytes))
        echo "  packed $cur_pack_id (faces): $cur_count entries, $((actual_bytes / 1024 / 1024)) MiB"

        cur_pack_id=""
        cur_tmp_pack=""
        cur_raw_idx=""
        cur_offset=8
        cur_count=0
    }

    stream_faces_listing() {
        listing_tsv="$1"
        [ -s "$listing_tsv" ] || return 0
        sorted_tsv="$WORK_DIR/faces_bucket_sorted.tsv"
        chunks_dir="$WORK_DIR/faces_chunks"
        rm -rf "$chunks_dir"
        mkdir -p "$chunks_dir"

        sort "$listing_tsv" > "$sorted_tsv"
        b_cnt=$(wc -l < "$sorted_tsv" | tr -d ' \t\r\n')
        faces_files_seen=$((faces_files_seen + b_cnt))

        awk -F '\t' \
            -v target="$TARGET_BYTES" \
            -v cur_off="$cur_offset" \
            -v cur_cnt="$cur_count" \
            -v outdir="$chunks_dir" \
            '
            BEGIN {
                chunk = 1
                f_out = outdir "/" chunk ".files"
                i_out = outdir "/" chunk ".idx"
                meta = outdir "/chunks.meta"
                c_cnt = 0
                c_start_off = cur_off
            }
            {
                key = $1
                sz = $2 + 0
                fpath = $3
                if (sz <= 0) next
                if (cur_cnt > 0 && (cur_off + sz) > target) {
                    close(f_out)
                    close(i_out)
                    print chunk "\t1\t" cur_off "\t" cur_cnt >> meta
                    chunk++
                    f_out = outdir "/" chunk ".files"
                    i_out = outdir "/" chunk ".idx"
                    cur_off = 8
                    cur_cnt = 0
                    c_cnt = 0
                }
                print fpath >> f_out
                print key "\t" cur_off "\t" sz >> i_out
                cur_off += sz
                cur_cnt++
                c_cnt++
            }
            END {
                if (c_cnt > 0) {
                    close(f_out)
                    close(i_out)
                    print chunk "\t0\t" cur_off "\t" cur_cnt >> meta
                }
            }' "$sorted_tsv"
        rm -f "$sorted_tsv"

        if [ -s "$chunks_dir/chunks.meta" ]; then
            while IFS="$TAB" read -r chunk_id should_roll next_off next_cnt; do
                if [ -z "$cur_pack_id" ]; then
                    start_faces_pack
                fi
                append_files_nul "$chunks_dir/${chunk_id}.files" "$cur_tmp_pack"
                cat "$chunks_dir/${chunk_id}.idx" >> "$cur_raw_idx"
                if [ -n "$ALL_LOOSE_LIST" ]; then
                    cat "$chunks_dir/${chunk_id}.files" >> "$ALL_LOOSE_LIST"
                fi
                cur_offset="$next_off"
                cur_count="$next_cnt"
                if [ "$should_roll" -eq 1 ]; then
                    finalize_faces_pack
                fi
            done < "$chunks_dir/chunks.meta"
        fi
        rm -rf "$chunks_dir"
    }

    if [ -s "$buckets_file" ]; then
        cur_tsv="$WORK_DIR/faces_cur_bucket.tsv"
        while IFS= read -r b1; do
            bucket_idx_counter=$((bucket_idx_counter + 1))
            scan_bucket_ls "$kind_dir/$b1" "$kind_prefix" "" > "$cur_tsv"
            stream_faces_listing "$cur_tsv"
            rm -f "$cur_tsv"
            if [ $((bucket_idx_counter % 16)) -eq 0 ] || [ "$bucket_idx_counter" -eq "$total_buckets" ]; then
                now_sec=$(date +%s 2>/dev/null || echo "$faces_start_sec")
                echo "  [faces ${bucket_idx_counter}/${total_buckets}] files=${faces_files_seen} elapsed=$((now_sec - faces_start_sec))s"
            fi
        done < "$buckets_file"
    fi

    if [ "$has_stray" -eq 1 ]; then
        stray_tsv="$WORK_DIR/faces_stray.tsv"
        scan_bucket_ls "$kind_dir" "$kind_prefix" "-maxdepth 1" > "$stray_tsv"
        stream_faces_listing "$stray_tsv"
        rm -f "$stray_tsv"
    fi

    finalize_faces_pack
}

# Run grid first and publish checkpoint manifest so phone can sync grid immediately while faces runs.
process_grid
if [ -s "$GRID_MANIFEST_ENTRIES" ] && [ -d "$THUMBS_DIR/faces" ]; then
    write_manifest_file "$PACKS_DIR/manifest.json" 0 1
    echo "Checkpoint manifest published (grid packs ready while faces streams) ..."
fi

process_faces

if [ "$TOTAL_PACKS" -eq 0 ]; then
    echo "No loose faces/grid .webp thumbnails found under $THUMBS_DIR."
    exit 0
fi

# Final atomic swap: faces entries first, then grid entries.
write_manifest_file "$PACKS_DIR/manifest.json" 1 1

# Clean up any superseded pack/idx files no longer referenced by manifest.json.
for existing_f in "$PACKS_DIR"/*.tpack "$PACKS_DIR"/*.tidx; do
    [ -e "$existing_f" ] || continue
    base=$(basename "$existing_f")
    if ! grep -Fxq "$base" "$KEEP_LIST"; then
        rm -f "$existing_f"
    fi
done

if [ "$PRUNE_LOOSE" -eq 1 ] && [ -s "$ALL_LOOSE_LIST" ]; then
    echo "Pruning loose faces/grid .webp files after verified manifest swap ..."
    tr '\n' '\0' < "$ALL_LOOSE_LIST" | xargs -0 rm -f
fi

END_SEC=$(date +%s 2>/dev/null || echo "$START_SEC")
ELAPSED=$((END_SEC - START_SEC))
TOTAL_MB=$(awk -v b="$TOTAL_BYTES" 'BEGIN { printf "%.1f", b / 1048576.0 }')
echo "Done: packs=$TOTAL_PACKS entries=$TOTAL_ENTRIES totalMB=$TOTAL_MB elapsedSec=$ELAPSED"
