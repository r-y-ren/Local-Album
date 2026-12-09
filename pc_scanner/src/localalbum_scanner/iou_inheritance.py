"""IoU >= 0.5 cluster annotation (personName & identity tags) inheritance across face model upgrades."""

from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import Any, Iterable, Mapping, Sequence

from localalbum_scanner.protocol import DeltaOp


def _normalize_tag_key(raw: str) -> str:
    return raw.strip().lstrip("#").strip().lower()


def _display_tag_name(raw: str) -> str:
    return raw.strip().lstrip("#").strip()


@dataclass(frozen=True)
class FaceBoxRecord:
    media_key: str = ""
    file_path: str = ""
    face_key: str = ""
    cluster_uuid: str | None = None
    box_left: float = 0.0
    box_top: float = 0.0
    box_right: float = 0.0
    box_bottom: float = 0.0
    person_name: str | None = None

    @property
    def image_key(self) -> str:
        return self.media_key or self.file_path

    @property
    def box(self) -> tuple[float, float, float, float]:
        return (self.box_left, self.box_top, self.box_right, self.box_bottom)

    @classmethod
    def from_any(cls, item: FaceBoxRecord | Mapping[str, Any]) -> FaceBoxRecord:
        if isinstance(item, FaceBoxRecord):
            return item
        cluster_uuid = item.get("clusterUuid") or item.get("cluster_uuid")
        if cluster_uuid is None and item.get("clusterId") is not None:
            cid = str(item["clusterId"]).strip()
            if cid:
                cluster_uuid = f"clu-{cid}"
        return cls(
            media_key=str(item.get("mediaKey") or item.get("media_key") or ""),
            file_path=str(item.get("filePath") or item.get("file_path") or ""),
            face_key=str(item.get("faceKey") or item.get("face_key") or ""),
            cluster_uuid=str(cluster_uuid) if cluster_uuid is not None and str(cluster_uuid).strip() else None,
            box_left=float(item.get("boxLeft", item.get("box_left", 0.0))),
            box_top=float(item.get("boxTop", item.get("box_top", 0.0))),
            box_right=float(item.get("boxRight", item.get("box_right", 0.0))),
            box_bottom=float(item.get("boxBottom", item.get("box_bottom", 0.0))),
            person_name=(
                str(item["personName"])
                if item.get("personName") is not None
                else (str(item["person_name"]) if item.get("person_name") is not None else None)
            ),
        )


@dataclass(frozen=True)
class ClusterMeta:
    cluster_uuid: str
    person_name: str | None = None
    status: str = "ACTIVE"
    updated_at_ms: int = 0

    @classmethod
    def from_any(
        cls,
        item: ClusterMeta | Mapping[str, Any],
        cluster_uuid_hint: str | None = None,
    ) -> ClusterMeta:
        if isinstance(item, ClusterMeta):
            return item
        cid = item.get("clusterUuid") or item.get("cluster_uuid") or cluster_uuid_hint
        if (cid is None or not str(cid).strip()) and item.get("clusterId") is not None:
            cid = f"clu-{item['clusterId']}"
        if cid is None or not str(cid).strip():
            raise ValueError("ClusterMeta requires a non-empty cluster_uuid")
        raw_name = item.get("personName", item.get("person_name"))
        return cls(
            cluster_uuid=str(cid),
            person_name=str(raw_name) if raw_name is not None else None,
            status=str(item.get("status") or "ACTIVE"),
            updated_at_ms=int(item.get("updatedAtMs", item.get("updated_at_ms", item.get("updatedAt", 0))) or 0),
        )


@dataclass(frozen=True)
class FaceDeltaOverrides:
    removed_face_keys: frozenset[str] = frozenset()
    reassigned_faces: dict[str, str] = field(default_factory=dict)
    person_names: dict[str, str | None] = field(default_factory=dict)
    person_tags: dict[str, set[str]] = field(default_factory=dict)
    removed_person_tags: dict[str, set[str]] = field(default_factory=dict)
    hidden_clusters: dict[str, bool] = field(default_factory=dict)
    merged_clusters: dict[str, str] = field(default_factory=dict)
    person_name_clocks: dict[str, tuple[int, str, str]] = field(default_factory=dict)
    hide_clocks: dict[str, tuple[int, str, str]] = field(default_factory=dict)
    tag_op_states: dict[tuple[str, str], tuple[tuple[int, str, str], bool, str]] = field(default_factory=dict)
    merge_clocks: dict[str, tuple[int, str, str]] = field(default_factory=dict)

    @classmethod
    def from_delta_ops(cls, ops: Sequence[DeltaOp]) -> FaceDeltaOverrides:
        """Build face/cluster overrides from canonical 18-op `DeltaOp` stream using LWW."""
        sorted_ops = sorted(ops, key=lambda o: (o.timestampMs, o.deviceId, o.opId))

        removed: set[str] = set()
        reassigned: dict[str, str] = {}
        face_clocks: dict[str, tuple[int, str]] = {}

        names: dict[str, str | None] = {}
        name_clocks: dict[str, tuple[int, str, str]] = {}

        hidden: dict[str, bool] = {}
        hide_clocks: dict[str, tuple[int, str, str]] = {}

        tag_states: dict[tuple[str, str], tuple[tuple[int, str, str], bool, str]] = {}
        merged: dict[str, str] = {}
        merge_clocks: dict[str, tuple[int, str, str]] = {}

        for op in sorted_ops:
            clock = op.lww_key()
            full_clock = (op.timestampMs, op.deviceId, op.opId)
            p = op.payload

            if op.opType == "FACE_REMOVE_OR_REASSIGN":
                face_key = str(p.get("faceKey") or "").strip()
                if not face_key:
                    continue
                if face_clocks.get(face_key, (-1, "")) > clock:
                    continue
                face_clocks[face_key] = clock
                action = str(p.get("action") or "").strip().upper()
                target = p.get("targetClusterUuid")
                if action == "REMOVE" or (action == "" and not target):
                    removed.add(face_key)
                    reassigned.pop(face_key, None)
                elif action == "REASSIGN" and target is not None and str(target).strip():
                    removed.discard(face_key)
                    reassigned[face_key] = str(target).strip()

            elif op.opType == "PERSON_NAME_SET":
                cid = str(p.get("clusterUuid") or "").strip()
                if not cid:
                    continue
                if name_clocks.get(cid, (-1, "", "")) > full_clock:
                    continue
                name_clocks[cid] = full_clock
                raw_name = p.get("personName")
                names[cid] = str(raw_name) if raw_name is not None and str(raw_name).strip() else None

            elif op.opType == "PERSON_HIDE":
                cid = str(p.get("clusterUuid") or "").strip()
                if not cid:
                    continue
                if hide_clocks.get(cid, (-1, "", "")) > full_clock:
                    continue
                hide_clocks[cid] = full_clock
                if "hidden" in p:
                    hidden[cid] = bool(p["hidden"])
                else:
                    hidden[cid] = str(p.get("status") or "").upper() == "HIDDEN"

            elif op.opType in ("PERSON_TAG_ADD", "PERSON_TAG_REMOVE"):
                cid = str(p.get("clusterUuid") or "").strip()
                raw_tag = str(p.get("tagName") or p.get("normalizedTag") or "")
                norm_tag = _normalize_tag_key(str(p.get("normalizedTag") or raw_tag))
                disp_tag = _display_tag_name(raw_tag) or norm_tag
                if not cid or not norm_tag:
                    continue
                key = (cid, norm_tag)
                prev = tag_states.get(key)
                if prev is not None and prev[0] > full_clock:
                    continue
                tag_states[key] = (full_clock, op.opType == "PERSON_TAG_ADD", disp_tag)

            elif op.opType == "FACE_MERGE":
                raw_target_cid = str(p.get("targetClusterUuid") or "").strip()
                if not raw_target_cid:
                    continue
                target_cid = _resolve_cluster_chain(raw_target_cid, merged)
                sources: list[str] = []
                if p.get("sourceClusterUuid"):
                    sources.append(str(p["sourceClusterUuid"]).strip())
                for s in p.get("sourceClusterUuids") or ():
                    if str(s).strip():
                        sources.append(str(s).strip())
                for raw_src_cid in sources:
                    eff_src = _resolve_cluster_chain(raw_src_cid, merged)
                    if not raw_src_cid or not eff_src or eff_src == target_cid:
                        continue
                    if raw_src_cid not in merged:
                        merged[raw_src_cid] = target_cid
                        merge_clocks[raw_src_cid] = full_clock
                    elif eff_src != raw_src_cid and eff_src not in merged:
                        merged[eff_src] = target_cid
                        merge_clocks[eff_src] = full_clock

        person_tags: dict[str, set[str]] = {}
        removed_person_tags: dict[str, set[str]] = {}
        for (cid, norm_tag), (_, is_active, disp_tag) in tag_states.items():
            if is_active:
                person_tags.setdefault(cid, set()).add(disp_tag)
            else:
                removed_person_tags.setdefault(cid, set()).add(norm_tag)

        return cls(
            removed_face_keys=frozenset(removed),
            reassigned_faces=reassigned,
            person_names=names,
            person_tags=person_tags,
            removed_person_tags=removed_person_tags,
            hidden_clusters=hidden,
            merged_clusters=merged,
            person_name_clocks=name_clocks,
            hide_clocks=hide_clocks,
            tag_op_states=tag_states,
            merge_clocks=merge_clocks,
        )


def _extract_box(box: Sequence[float] | Mapping[str, Any]) -> tuple[float, float, float, float]:
    if isinstance(box, Mapping):
        coords = (
            box.get("boxLeft", box.get("left", 0.0)),
            box.get("boxTop", box.get("top", 0.0)),
            box.get("boxRight", box.get("right", 0.0)),
            box.get("boxBottom", box.get("bottom", 0.0)),
        )
    elif isinstance(box, Sequence) and not isinstance(box, (str, bytes)) and len(box) == 4:
        coords = (box[0], box[1], box[2], box[3])
    else:
        raise ValueError(f"Invalid bounding box: {box!r}")

    out: list[float] = []
    for v in coords:
        if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(float(v)):
            raise ValueError(f"Bounding box coordinate must be finite number, got {v!r}")
        out.append(float(v))
    return out[0], out[1], out[2], out[3]


def compute_iou(
    box_a: Sequence[float] | Mapping[str, Any],
    box_b: Sequence[float] | Mapping[str, Any],
) -> float:
    """Compute Intersection-over-Union in [0.0, 1.0] for two normalized bounding boxes."""
    l1, t1, r1, b1 = _extract_box(box_a)
    l2, t2, r2, b2 = _extract_box(box_b)

    w1 = r1 - l1
    h1 = b1 - t1
    w2 = r2 - l2
    h2 = b2 - t2
    if w1 <= 0.0 or h1 <= 0.0 or w2 <= 0.0 or h2 <= 0.0:
        return 0.0

    inter_w = min(r1, r2) - max(l1, l2)
    inter_h = min(b1, b2) - max(t1, t2)
    if inter_w <= 0.0 or inter_h <= 0.0:
        return 0.0

    inter = inter_w * inter_h
    union = (w1 * h1) + (w2 * h2) - inter
    if union <= 0.0:
        return 0.0
    return max(0.0, min(1.0, inter / union))


def _cluster_chain_nodes(cid: str, merged_clusters: Mapping[str, str]) -> list[str]:
    nodes: list[str] = [cid]
    seen: set[str] = {cid}
    cur = cid
    while cur in merged_clusters:
        nxt = merged_clusters[cur]
        if not nxt or nxt in seen:
            break
        seen.add(nxt)
        nodes.append(nxt)
        cur = nxt
    return nodes


def _resolve_cluster_chain(cid: str, merged_clusters: Mapping[str, str]) -> str:
    return _cluster_chain_nodes(cid, merged_clusters)[-1]


def _max_chain_merge_clock(
    cid: str,
    merged_clusters: Mapping[str, str],
    merge_clocks: Mapping[str, tuple[int, str, str]],
) -> tuple[int, str, str] | None:
    nodes = _cluster_chain_nodes(cid, merged_clusters)
    if len(nodes) <= 1:
        return None
    clks = [merge_clocks[hop] for hop in nodes[:-1] if hop in merge_clocks]
    return max(clks) if clks else None


def _resolve_cluster_at_clock(
    cid: str,
    op_clock: tuple[int, str, str],
    merged_clusters: Mapping[str, str],
    merge_clocks: Mapping[str, tuple[int, str, str]],
) -> str:
    cur = cid
    seen: set[str] = {cur}
    while cur in merged_clusters:
        nxt = merged_clusters[cur]
        m_clk = merge_clocks.get(cur)
        if not nxt or nxt in seen or m_clk is None or op_clock < m_clk:
            break
        seen.add(nxt)
        cur = nxt
    return cur


def inherit_cluster_annotations(
    old_faces: Sequence[FaceBoxRecord | Mapping[str, Any]],
    new_faces: Sequence[FaceBoxRecord | Mapping[str, Any]],
    old_cluster_meta: Mapping[str, ClusterMeta | Mapping[str, Any]] | Sequence[ClusterMeta | Mapping[str, Any]],
    old_cluster_tags: Mapping[str, Iterable[str]],
    delta_overrides: FaceDeltaOverrides | Sequence[DeltaOp] | None = None,
    iou_threshold: float = 0.5,
) -> tuple[dict[str, ClusterMeta], dict[str, set[str]]]:
    """Inherit personName and identity tags onto new clusters via same-image IoU >= threshold majority vote."""
    if isinstance(iou_threshold, bool) or not isinstance(iou_threshold, (int, float)) or not (0.0 < float(iou_threshold) <= 1.0):
        raise ValueError(f"iou_threshold must be in (0.0, 1.0], got {iou_threshold!r}")
    threshold = float(iou_threshold)

    if delta_overrides is None:
        overrides = FaceDeltaOverrides()
    elif isinstance(delta_overrides, FaceDeltaOverrides):
        overrides = delta_overrides
    else:
        overrides = FaceDeltaOverrides.from_delta_ops(delta_overrides)

    merged_map = overrides.merged_clusters

    parsed_old_meta: list[ClusterMeta] = []
    if isinstance(old_cluster_meta, Mapping):
        for k, v in old_cluster_meta.items():
            parsed_old_meta.append(ClusterMeta.from_any(v, cluster_uuid_hint=str(k)))
    else:
        for item in old_cluster_meta:
            parsed_old_meta.append(ClusterMeta.from_any(item))

    # Pass 1: Resolve direct (non-merged-away) cluster metadata first so target's
    # own status and updatedAtMs always take precedence over sources.
    old_meta_by_cid: dict[str, ClusterMeta] = {}
    effective_meta: dict[str, ClusterMeta] = {}
    deferred_merged_meta: list[tuple[ClusterMeta, str]] = []
    for meta in parsed_old_meta:
        old_meta_by_cid[meta.cluster_uuid] = meta
        target_cid = _resolve_cluster_chain(meta.cluster_uuid, merged_map)
        if target_cid == meta.cluster_uuid:
            effective_meta[target_cid] = ClusterMeta(
                cluster_uuid=target_cid,
                person_name=meta.person_name,
                status=meta.status,
                updated_at_ms=meta.updated_at_ms,
            )
        else:
            deferred_merged_meta.append((meta, target_cid))

    for meta, target_cid in deferred_merged_meta:
        prev = effective_meta.get(target_cid)
        if prev is None:
            effective_meta[target_cid] = ClusterMeta(
                cluster_uuid=target_cid,
                person_name=None,
                status="ACTIVE",
                updated_at_ms=meta.updated_at_ms,
            )
        elif meta.updated_at_ms > prev.updated_at_ms:
            effective_meta[target_cid] = ClusterMeta(
                cluster_uuid=target_cid,
                person_name=prev.person_name,
                status=prev.status,
                updated_at_ms=meta.updated_at_ms,
            )

    # Pass 2: Evaluate PERSON_NAME_SET + old_cluster_meta bottom-up across each
    # target cluster's merge tree using _resolve_cluster_at_clock, matching Compactor.
    eff_name_ops: dict[str, tuple[tuple[int, str, str] | None, str | None, bool]] = {}
    for raw_cid, name_override in overrides.person_names.items():
        clk = overrides.person_name_clocks.get(raw_cid)
        name_val = str(name_override) if name_override is not None and str(name_override).strip() else None
        if clk is not None and overrides.merge_clocks:
            eff_cid = _resolve_cluster_at_clock(raw_cid, clk, merged_map, overrides.merge_clocks)
        else:
            eff_cid = raw_cid
        is_direct_cid = raw_cid == _resolve_cluster_chain(raw_cid, merged_map)
        prev_op = eff_name_ops.get(eff_cid)
        if prev_op is None:
            eff_name_ops[eff_cid] = (clk, name_val, is_direct_cid)
        elif clk is not None and prev_op[0] is not None:
            if clk >= prev_op[0]:
                eff_name_ops[eff_cid] = (clk, name_val, is_direct_cid)
        elif clk is not None and prev_op[0] is None:
            eff_name_ops[eff_cid] = (clk, name_val, is_direct_cid)
        elif clk is None and prev_op[0] is None and is_direct_cid and not prev_op[2]:
            eff_name_ops[eff_cid] = (clk, name_val, is_direct_cid)

    name_nodes_by_target: dict[str, set[str]] = {}
    for cid in set(old_meta_by_cid.keys()) | set(eff_name_ops.keys()):
        target_cid = _resolve_cluster_chain(cid, merged_map)
        name_nodes_by_target.setdefault(target_cid, set()).add(cid)

    def _name_origin_sort_key(
        origin_cid: str,
    ) -> tuple[tuple[tuple[int, str, str], ...], int, int, str]:
        chain = _cluster_chain_nodes(origin_cid, merged_map)
        m_path = tuple(reversed([overrides.merge_clocks[hop] for hop in chain[:-1] if hop in overrides.merge_clocks]))
        has_direct_op = 0 if origin_cid in eff_name_ops else 1
        return (m_path, has_direct_op, -len(chain), origin_cid)

    explicitly_cleared_targets: set[str] = set()
    explicitly_cleared_nodes: set[str] = set()
    for target_cid, seed_nodes in name_nodes_by_target.items():
        tree_nodes: set[str] = set()
        node_chain: dict[str, list[str]] = {}
        for node in seed_nodes:
            chain = _cluster_chain_nodes(node, merged_map)
            for idx, hop in enumerate(chain):
                tree_nodes.add(hop)
                node_chain.setdefault(hop, chain[idx:])

        incoming_candidates: dict[str, list[tuple[str, str]]] = {}
        for node in sorted(tree_nodes, key=lambda n: (-len(node_chain[n]), n)):
            surviving: tuple[str, str] | None = None
            if node in eff_name_ops:
                _, u_name, _ = eff_name_ops[node]
                if u_name is not None:
                    surviving = (u_name, node)
                else:
                    explicitly_cleared_nodes.add(node)
                    if node == target_cid:
                        explicitly_cleared_targets.add(target_cid)
            else:
                old_m = old_meta_by_cid.get(node)
                if old_m is not None and old_m.person_name and old_m.person_name.strip():
                    surviving = (old_m.person_name, node)
                else:
                    cands = incoming_candidates.get(node, [])
                    if cands:
                        surviving = min(cands, key=lambda item: _name_origin_sort_key(item[1]))

            if node == target_cid:
                resolved_name = surviving[0] if surviving is not None else None
                prev = effective_meta.get(target_cid)
                if prev is not None:
                    effective_meta[target_cid] = ClusterMeta(
                        cluster_uuid=target_cid,
                        person_name=resolved_name,
                        status=prev.status,
                        updated_at_ms=prev.updated_at_ms,
                    )
                elif resolved_name is not None:
                    effective_meta[target_cid] = ClusterMeta(
                        cluster_uuid=target_cid,
                        person_name=resolved_name,
                    )
            elif surviving is not None:
                chain = node_chain[node]
                if len(chain) > 1:
                    parent = chain[1]
                    incoming_candidates.setdefault(parent, []).append(surviving)

    winning_hide_ops: dict[str, tuple[tuple[int, tuple[int, str, str], int], bool]] = {}
    for raw_cid, is_hidden in overrides.hidden_clusters.items():
        target_cid = _resolve_cluster_chain(raw_cid, merged_map)
        clk = overrides.hide_clocks.get(raw_cid)
        if raw_cid != target_cid:
            merge_clk = _max_chain_merge_clock(raw_cid, merged_map, overrides.merge_clocks)
            if clk is not None and merge_clk is not None and clk < merge_clk:
                continue
        is_direct = 1 if raw_cid == target_cid else 0
        priority = (1, clk, is_direct) if clk is not None else (0, (-1, "", ""), is_direct)
        prev_hide = winning_hide_ops.get(target_cid)
        if prev_hide is None or priority >= prev_hide[0]:
            winning_hide_ops[target_cid] = (priority, bool(is_hidden))

    for target_cid, (_, is_hidden) in winning_hide_ops.items():
        prev = effective_meta.get(target_cid)
        effective_meta[target_cid] = ClusterMeta(
            cluster_uuid=target_cid,
            person_name=prev.person_name if prev is not None else None,
            status="HIDDEN" if is_hidden else "ACTIVE",
            updated_at_ms=prev.updated_at_ms if prev is not None else 0,
        )

    # Resolve tags with per-op LWW across merged clusters.
    raw_old_tags: dict[str, dict[str, str]] = {}
    for raw_cid, tags in old_cluster_tags.items():
        cid_str = str(raw_cid)
        bucket = raw_old_tags.setdefault(cid_str, {})
        for tag in tags:
            disp = _display_tag_name(str(tag))
            norm = _normalize_tag_key(disp)
            if norm:
                bucket.setdefault(norm, disp)

    if overrides.tag_op_states:
        for (raw_cid, norm_tag), (_clk, is_active, _disp) in overrides.tag_op_states.items():
            if not is_active and raw_cid in raw_old_tags:
                raw_old_tags[raw_cid].pop(norm_tag, None)
    else:
        for raw_cid, removed_tags in overrides.removed_person_tags.items():
            if raw_cid in raw_old_tags:
                for tag in removed_tags:
                    raw_old_tags[raw_cid].pop(_normalize_tag_key(str(tag)), None)

    effective_tags: dict[str, dict[str, str]] = {}
    for raw_cid, bucket in raw_old_tags.items():
        target_cid = _resolve_cluster_chain(raw_cid, merged_map)
        target_bucket = effective_tags.setdefault(target_cid, {})
        for norm, disp in bucket.items():
            target_bucket.setdefault(norm, disp)

    if overrides.tag_op_states:
        eff_ops_by_target: dict[
            tuple[str, str],
            dict[str, tuple[tuple[int, str, str], bool, str]],
        ] = {}
        for (raw_cid, norm_tag), (clk, is_active, disp_tag) in overrides.tag_op_states.items():
            eff_cid = _resolve_cluster_at_clock(raw_cid, clk, merged_map, overrides.merge_clocks)
            target_cid = _resolve_cluster_chain(eff_cid, merged_map)
            node_ops = eff_ops_by_target.setdefault((target_cid, norm_tag), {})
            prev_op = node_ops.get(eff_cid)
            if prev_op is None or clk >= prev_op[0]:
                node_ops[eff_cid] = (clk, is_active, disp_tag)

        old_tag_nodes_by_target: dict[tuple[str, str], dict[str, str]] = {}
        for raw_cid, bucket in raw_old_tags.items():
            target_cid = _resolve_cluster_chain(raw_cid, merged_map)
            for norm_tag, disp_tag in bucket.items():
                old_tag_nodes_by_target.setdefault((target_cid, norm_tag), {})[raw_cid] = disp_tag

        for (target_cid, norm_tag), node_ops in eff_ops_by_target.items():
            old_nodes = old_tag_nodes_by_target.get((target_cid, norm_tag), {})
            tree_nodes: set[str] = set()
            node_chain: dict[str, list[str]] = {}
            for node in set(node_ops.keys()) | set(old_nodes.keys()):
                chain = _cluster_chain_nodes(node, merged_map)
                for idx, hop in enumerate(chain):
                    tree_nodes.add(hop)
                    node_chain.setdefault(hop, chain[idx:])

            incoming_sources: dict[
                str,
                list[tuple[tuple[int, str, str], str, tuple[int, str, str] | None, tuple[tuple[int, str], ...], str]],
            ] = {}
            for node in sorted(tree_nodes, key=lambda n: (-len(node_chain[n]), n)):
                incoming = incoming_sources.get(node, [])
                direct_op = node_ops.get(node)
                if direct_op is not None:
                    u_clk, u_active, u_disp = direct_op
                    if u_active:
                        surviving: list[tuple[tuple[int, str, str], str, tuple[int, str, str] | None, tuple[tuple[int, str], ...], str]] = [
                            (u_clk, u_disp, None, (), node)
                        ] + [
                            (s_clk, s_disp, s_m_eff, s_m_path, s_origin)
                            for s_clk, s_disp, s_m_eff, s_m_path, s_origin in incoming
                            if s_clk[:2] > u_clk[:2]
                        ]
                    else:
                        surviving = [
                            (s_clk, s_disp, s_m_eff, s_m_path, s_origin)
                            for s_clk, s_disp, s_m_eff, s_m_path, s_origin in incoming
                            if s_clk[:2] > u_clk[:2] and (s_m_eff is None or u_clk < s_m_eff)
                        ]
                else:
                    surviving = list(incoming)
                    if node in old_nodes:
                        surviving.append(((-1, "", ""), old_nodes[node], None, (), node))

                if node == target_cid:
                    if surviving:
                        best_ts_dev = max(item[0][:2] for item in surviving)
                        top_candidates = [item for item in surviving if item[0][:2] == best_ts_dev]
                        _, best_disp, _, _, _ = min(
                            top_candidates,
                            key=lambda item: (
                                len(_cluster_chain_nodes(item[4], merged_map)),
                                item[3],
                                item[4],
                                item[0][2],
                            ),
                        )
                        effective_tags.setdefault(target_cid, {})[norm_tag] = best_disp
                    else:
                        bucket = effective_tags.get(target_cid)
                        if bucket:
                            bucket.pop(norm_tag, None)
                else:
                    chain = node_chain[node]
                    if len(chain) > 1:
                        parent = chain[1]
                        m_edge = overrides.merge_clocks.get(node)
                        bucket_in = incoming_sources.setdefault(parent, [])
                        for s_clk, s_disp, s_m_eff, s_m_path, s_origin in surviving:
                            if s_m_eff is None:
                                next_m_eff = m_edge
                            elif m_edge is None:
                                next_m_eff = s_m_eff
                            else:
                                next_m_eff = max(s_m_eff, m_edge)
                            next_m_path = ((m_edge[:2],) + s_m_path) if m_edge is not None else s_m_path
                            bucket_in.append((s_clk, s_disp, next_m_eff, next_m_path, s_origin))
    else:
        for raw_cid, added_tags in overrides.person_tags.items():
            target_cid = _resolve_cluster_chain(raw_cid, merged_map)
            bucket = effective_tags.setdefault(target_cid, {})
            for tag in added_tags:
                disp = _display_tag_name(str(tag))
                norm = _normalize_tag_key(disp)
                if norm:
                    bucket[norm] = disp

        for raw_cid, removed_tags in overrides.removed_person_tags.items():
            target_cid = _resolve_cluster_chain(raw_cid, merged_map)
            bucket = effective_tags.get(target_cid)
            if bucket:
                for tag in removed_tags:
                    bucket.pop(_normalize_tag_key(str(tag)), None)

    parsed_old = [FaceBoxRecord.from_any(f) for f in old_faces]
    parsed_new = [FaceBoxRecord.from_any(f) for f in new_faces]

    old_by_image: dict[str, list[tuple[FaceBoxRecord, str]]] = {}
    for face in parsed_old:
        if face.face_key and face.face_key in overrides.removed_face_keys:
            continue
        raw_cid = overrides.reassigned_faces.get(face.face_key, face.cluster_uuid)
        if not raw_cid:
            continue
        eff_cid = _resolve_cluster_chain(raw_cid, merged_map)
        chain_from_face = _cluster_chain_nodes(face.cluster_uuid, merged_map) if face.cluster_uuid else []
        chain_from_raw = _cluster_chain_nodes(raw_cid, merged_map)
        name_explicitly_overridden = (
            eff_cid in explicitly_cleared_targets
            or any(
                cid in overrides.person_names
                or cid in eff_name_ops
                or cid in explicitly_cleared_nodes
                for cid in (*chain_from_face, *chain_from_raw)
            )
        )
        if face.person_name and not name_explicitly_overridden:
            prev = effective_meta.get(eff_cid)
            if prev is None:
                effective_meta[eff_cid] = ClusterMeta(cluster_uuid=eff_cid, person_name=face.person_name)
            elif not (prev.person_name and prev.person_name.strip()):
                effective_meta[eff_cid] = ClusterMeta(
                    cluster_uuid=eff_cid,
                    person_name=face.person_name,
                    status=prev.status,
                    updated_at_ms=prev.updated_at_ms,
                )
        if not face.image_key:
            continue
        old_by_image.setdefault(face.image_key, []).append((face, eff_cid))

    def _is_annotated_cluster(cid: str) -> bool:
        meta = effective_meta.get(cid)
        has_name = bool(meta and meta.person_name and meta.person_name.strip())
        has_status = bool(meta and meta.status != "ACTIVE")
        has_tags = bool(effective_tags.get(cid))
        return has_name or has_status or has_tags

    # votes[new_cluster_uuid][old_cluster_uuid] -> [count, iou_sum]
    votes: dict[str, dict[str, tuple[int, float]]] = {}
    for new_face in parsed_new:
        if not new_face.cluster_uuid or not new_face.image_key:
            continue
        if new_face.face_key and new_face.face_key in overrides.removed_face_keys:
            continue
        candidates = old_by_image.get(new_face.image_key)
        if not candidates:
            continue

        best_match: tuple[float, str] | None = None
        for old_face, old_cid in candidates:
            if not _is_annotated_cluster(old_cid):
                continue
            iou = compute_iou(old_face.box, new_face.box)
            if iou < threshold:
                continue
            if best_match is None or (iou > best_match[0]) or (iou == best_match[0] and old_cid < best_match[1]):
                best_match = (iou, old_cid)

        if best_match is None:
            continue
        matched_iou, matched_old_cid = best_match
        per_new = votes.setdefault(new_face.cluster_uuid, {})
        prev_cnt, prev_sum = per_new.get(matched_old_cid, (0, 0.0))
        per_new[matched_old_cid] = (prev_cnt + 1, prev_sum + matched_iou)

    out_meta: dict[str, ClusterMeta] = {}
    out_tags: dict[str, set[str]] = {}
    for new_cid, old_votes in votes.items():
        winning_old_cid = min(
            old_votes.keys(),
            key=lambda cid: (-old_votes[cid][0], -round(old_votes[cid][1], 9), cid),
        )
        win_meta = effective_meta.get(winning_old_cid) or ClusterMeta(cluster_uuid=winning_old_cid)
        out_meta[new_cid] = ClusterMeta(
            cluster_uuid=new_cid,
            person_name=win_meta.person_name,
            status=win_meta.status,
            updated_at_ms=win_meta.updated_at_ms,
        )
        win_tags = effective_tags.get(winning_old_cid)
        if win_tags:
            out_tags[new_cid] = set(win_tags.values())
        else:
            out_tags[new_cid] = set()

    return out_meta, out_tags
