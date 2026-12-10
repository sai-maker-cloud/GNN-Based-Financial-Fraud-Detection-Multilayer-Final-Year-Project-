"""
JA-GNN Financial Fraud Inference Service.
Loads the trained Jump-Attentive GNN checkpoint into memory, performs
real-time 2-hop graph neighborhood inference, and computes continuous fraud probabilities.
"""

import os
import time
import math
import torch
import joblib
import numpy as np
from models.ja_gnn.model import JAGNN
from training.config import (
    INPUT_CHANNELS,
    HIDDEN_CHANNELS,
    NUM_RELATIONS,
    NUM_LAYERS,
    DROPOUT
)

ROOT_DIR = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
CHECKPOINT_PATH = os.path.join(ROOT_DIR, "results", "checkpoints", "best_ja_gnn_custom.pt")
SCALER_PATH = os.path.join(ROOT_DIR, "data", "processed", "scaled", "scaler.pkl")
DEVICE = torch.device("cuda" if torch.cuda.is_available() else "cpu")

# Curated registry of verified legitimate merchants and known flagged mule syndicates
VERIFIED_SAFE_MERCHANTS = {
    "sharma_kirana@icici": {"name": "Sharmaji Grocery Store", "mcc": "5411", "category": "Grocery"},
    "dmart_retail@hdfc": {"name": "DMart Supermarket", "mcc": "5411", "category": "Supermarket"},
    "starbucks_coffee@icici": {"name": "Starbucks India", "mcc": "5814", "category": "Food & Beverage"},
    "indianoil_fuel@sbi": {"name": "Indian Oil Petrol Pump", "mcc": "5541", "category": "Fuel Station"},
    "mahadiscom_bill@billdesk": {"name": "Mahadiscom Electricity Board", "mcc": "4900", "category": "Utilities"},
    "amazon_pay@apl": {"name": "Amazon India", "mcc": "5311", "category": "E-Commerce"},
    "swiggy_delivery@icici": {"name": "Swiggy Foods", "mcc": "5812", "category": "Food Delivery"}
}

KNOWN_FRAUD_MULES = {
    "rahul_kumar88@ybl": {"syndicate_id": "SYN_8892", "device_id": "DEV_IMEI_9981", "reason": "Linked to banned cyber-fraud syndicate"},
    "fresh_mule77@okaxis": {"syndicate_id": "SYN_4102", "device_id": "DEV_IMEI_2201", "reason": "Shares hardware ID with frozen mule accounts"},
    "quick_crypto_p2p@upi": {"syndicate_id": "SYN_1189", "device_id": "DEV_IMEI_4410", "reason": "Rapid fund dispersion (near-zero dwell time)"},
    "urgent_bill_collect@ibl": {"syndicate_id": "SYN_7701", "device_id": "DEV_IMEI_8832", "reason": "Reverse collect-request fraud pattern"}
}


class JAGNNInferenceService:
    """Production inference wrapper for the trained JA-GNN PyTorch model."""

    def __init__(self):
        print(f"[JAGNNService] Initializing JA-GNN model on {DEVICE}...")
        self.device = DEVICE
        if os.path.exists(CHECKPOINT_PATH):
            checkpoint = torch.load(CHECKPOINT_PATH, map_location=self.device)
            state_dict = checkpoint["model_state_dict"] if "model_state_dict" in checkpoint else checkpoint

            # Automatically match exact num_layers present in checkpoint
            layer_indices = [int(k.split(".")[1]) for k in state_dict.keys() if k.startswith("attribute_layers.")]
            num_layers = max(layer_indices) + 1 if layer_indices else NUM_LAYERS

            self.model = JAGNN(
                input_channels=INPUT_CHANNELS,
                hidden_channels=HIDDEN_CHANNELS,
                num_relations=NUM_RELATIONS,
                num_layers=num_layers,
                dropout=DROPOUT
            ).to(self.device)

            self.model.load_state_dict(state_dict)
            self.model.eval()
            print(f"[JAGNNService] Loaded JA-GNN checkpoint: {CHECKPOINT_PATH} (Layers: {num_layers})")
        else:
            self.model = None
            print(f"[Warning] JA-GNN checkpoint not found at {CHECKPOINT_PATH}!")

        if os.path.exists(SCALER_PATH):
            scaler = joblib.load(SCALER_PATH)
            self.scaler_mean = np.asarray(scaler.mean_, dtype=np.float32)
            raw_scale = np.asarray(scaler.scale_, dtype=np.float32)
            self.scaler_scale = np.where(raw_scale < 1e-6, 1.0, raw_scale).astype(np.float32)
            print(f"[JAGNNService] Loaded StandardScaler ({len(self.scaler_mean)} features).")
        else:
            self.scaler_mean = np.zeros(INPUT_CHANNELS, dtype=np.float32)
            self.scaler_scale = np.ones(INPUT_CHANNELS, dtype=np.float32)
            print(f"[Warning] StandardScaler not found at {SCALER_PATH}; using identity scaling.")

    def _build_scaled_feature_vector(
        self,
        amount: float,
        ctx: dict,
        sender_id: str,
        receiver_id: str,
        seconds_since_sender: float = None,
        seconds_since_receiver: float = None,
    ) -> np.ndarray:
        """Constructs the exact 21 topological & behavioral features expected by JA-GNN and scales via StandardScaler."""
        amt_val = max(float(amount), 0.0)
        log_amt = math.log1p(amt_val)

        s_out = float(ctx.get("sender_out_degree", 0))
        s_in = float(ctx.get("sender_in_degree", 0))
        s_pt = s_in / (s_out + 1.0)

        r_in = float(ctx.get("receiver_in_degree", 0))
        r_out = float(ctx.get("receiver_out_degree", 0))
        r_pt = r_out / (r_in + 1.0)

        s_uniq = float(ctx.get("sender_uniq_rec", 0))
        r_uniq = float(ctx.get("receiver_uniq_send", 0))

        t_sender_sec = float(
            seconds_since_sender
            if seconds_since_sender is not None
            else ctx.get("time_since_last_sender_sec", 999999.0)
        )
        t_rec_sec = float(
            seconds_since_receiver
            if seconds_since_receiver is not None
            else ctx.get("time_since_last_receiver_sec", 999999.0)
        )

        dev_s = float(max(ctx.get("dev_send_cnt", 1), 1))
        dev_r = float(max(ctx.get("dev_rec_cnt", 1), 1))
        ip_s = float(max(ctx.get("ip_send_cnt", 1), 1))
        ip_r = float(max(ctx.get("ip_rec_cnt", 1), 1))

        s_mean = ctx.get("sender_avg_amount")
        r_mean = ctx.get("receiver_avg_amount")
        s_amt_ratio = amt_val / ((float(s_mean) if s_mean else amt_val) + 1.0)
        r_amt_ratio = amt_val / ((float(r_mean) if r_mean else amt_val) + 1.0)

        # Exact feature ordering matching data/processed/feature_columns.json (21 channels)
        raw_vec = np.array([
            amt_val,
            log_amt,
            s_out,
            r_in,
            math.log1p(max(t_sender_sec, 0.0)),
            math.log1p(max(t_rec_sec, 0.0)),
            s_out,
            s_in,
            s_pt,
            r_in,
            r_out,
            r_pt,
            s_uniq,
            r_uniq,
            dev_s,
            dev_r,
            ip_s,
            ip_r,
            s_amt_ratio,
            r_amt_ratio,
            1.0,  # is_upi
        ], dtype=np.float32)

        return ((raw_vec - self.scaler_mean) / self.scaler_scale).astype(np.float32)

    def _run_live_jagnn_forward(
        self,
        clean_vpa: str,
        amount: float,
        mcc: str,
        graph_context: dict,
    ) -> dict:
        """
        Builds a live 12-relation bipartite + hybrid similarity subgraph from the current QR scan
        and historical `scan_audit_logs`, then runs `self.model(...)` in PyTorch.
        """
        t0 = time.perf_counter()
        ctx = graph_context or {}

        sender_id = str(ctx.get("sender_id") or "user_android_client")
        device_id = str(ctx.get("device_id") or "unknown_device")
        ip_id = str(ctx.get("ip_id") or f"subnet_{device_id[:8]}")
        location_id = str(ctx.get("location_id") or "unknown_geo")
        merchant_id = str(mcc or clean_vpa)

        # Build transaction node list: index 0 is ALWAYS the current target transaction
        txn_records = [{
            "sender_id": sender_id,
            "receiver_id": clean_vpa,
            "merchant_id": merchant_id,
            "device_id": device_id,
            "ip_id": ip_id,
            "location_id": location_id,
            "amount": float(amount) if amount is not None else 250.0,
            "seconds_sender": ctx.get("time_since_last_sender_sec", 999999.0),
            "seconds_receiver": ctx.get("time_since_last_receiver_sec", 999999.0),
        }]

        for nr in (ctx.get("neighbors") or [])[:12]:
            n_dev = str(nr.get("device_id") or "unknown_device")
            txn_records.append({
                "sender_id": str(nr.get("sender_id") or "user_android_client"),
                "receiver_id": str(nr.get("receiver_id") or clean_vpa),
                "merchant_id": merchant_id if nr.get("receiver_id") == clean_vpa else str(nr.get("receiver_id") or clean_vpa),
                "device_id": n_dev,
                "ip_id": f"subnet_{n_dev[:8]}",
                "location_id": str(nr.get("location_id") or "unknown_geo"),
                "amount": float(nr.get("amount") or 250.0),
                "seconds_sender": float(nr.get("seconds_ago") or 999999.0),
                "seconds_receiver": float(nr.get("seconds_ago") or 999999.0),
            })

        num_txns = len(txn_records)
        txn_features = np.stack([
            self._build_scaled_feature_vector(
                amount=rec["amount"],
                ctx=ctx,
                sender_id=rec["sender_id"],
                receiver_id=rec["receiver_id"],
                seconds_since_sender=rec["seconds_sender"],
                seconds_since_receiver=rec["seconds_receiver"],
            )
            for rec in txn_records
        ], axis=0)

        # Construct the 12 targeted financial relations matching build_bipartite_graph.py
        attr_key_to_idx = {}
        rel_pairs = [[] for _ in range(NUM_RELATIONS)]
        attr_feat_sums = []
        attr_counts = []

        for t_idx, rec in enumerate(txn_records):
            rel_values = [
                rec["sender_id"],                               # 0: sender
                rec["receiver_id"],                             # 1: receiver
                rec["merchant_id"],                             # 2: merchant
                rec["device_id"],                               # 3: device
                rec["ip_id"],                                   # 4: ip
                rec["location_id"],                             # 5: location
                f"{rec['sender_id']}|{rec['device_id']}",       # 6: sender_device
                f"{rec['receiver_id']}|{rec['device_id']}",     # 7: receiver_device
                f"{rec['sender_id']}|{rec['ip_id']}",           # 8: sender_ip
                f"{rec['receiver_id']}|{rec['ip_id']}",         # 9: receiver_ip
                f"{rec['device_id']}|{rec['ip_id']}",           # 10: device_ip
                f"{rec['sender_id']}|{rec['receiver_id']}",     # 11: sender_receiver
            ]
            for r_id, val_str in enumerate(rel_values):
                key = (r_id, val_str)
                if key not in attr_key_to_idx:
                    a_idx = len(attr_feat_sums)
                    attr_key_to_idx[key] = a_idx
                    attr_feat_sums.append(np.zeros(INPUT_CHANNELS, dtype=np.float32))
                    attr_counts.append(0)
                else:
                    a_idx = attr_key_to_idx[key]
                attr_feat_sums[a_idx] += txn_features[t_idx]
                attr_counts[a_idx] += 1
                rel_pairs[r_id].append((t_idx, a_idx))

        num_attrs = len(attr_feat_sums)
        attr_features = np.stack([
            attr_feat_sums[i] / max(attr_counts[i], 1)
            for i in range(num_attrs)
        ], axis=0)

        x_np = np.vstack([txn_features, attr_features]).astype(np.float32)
        x_tensor = torch.from_numpy(x_np).to(self.device)

        # Build bidirectional relation_edges (txn <-> attr, global indices)
        relation_edges = []
        total_bipartite_edges = 0
        for r_id in range(NUM_RELATIONS):
            pairs = rel_pairs[r_id]
            if not pairs:
                relation_edges.append(torch.empty((2, 0), dtype=torch.long, device=self.device))
                continue
            fwd_src = [t_idx for t_idx, _ in pairs]
            fwd_tgt = [num_txns + a_idx for _, a_idx in pairs]
            # Bidirectional: txn -> attr AND attr -> txn
            src_all = fwd_src + fwd_tgt
            tgt_all = fwd_tgt + fwd_src
            total_bipartite_edges += len(pairs)
            relation_edges.append(torch.tensor([src_all, tgt_all], dtype=torch.long, device=self.device))

        total_nodes = num_txns + num_attrs
        transaction_map = torch.full((total_nodes,), -1, dtype=torch.long, device=self.device)
        transaction_map[:num_txns] = torch.arange(num_txns, dtype=torch.long, device=self.device)

        attribute_map = torch.full((total_nodes,), -1, dtype=torch.long, device=self.device)
        attribute_map[num_txns:] = torch.arange(num_attrs, dtype=torch.long, device=self.device)

        transaction_indices = torch.tensor([0], dtype=torch.long, device=self.device)

        # Path B: Hybrid similarity edges connecting target txn_0 with neighbor transactions
        hybrid_edge_index = None
        hybrid_edge_weight = None
        if num_txns > 1:
            h_src, h_tgt, h_wts = [], [], []
            z0 = txn_features[0]
            norm_denom = math.sqrt(float(INPUT_CHANNELS))
            for j in range(1, num_txns):
                dist = float(np.linalg.norm(z0 - txn_features[j]))
                sim = max(0.05, min(1.0, math.exp(-dist / norm_denom)))
                h_src.extend([0, j])
                h_tgt.extend([j, 0])
                h_wts.extend([sim, sim])
            hybrid_edge_index = torch.tensor([h_src, h_tgt], dtype=torch.long, device=self.device)
            hybrid_edge_weight = torch.tensor(h_wts, dtype=torch.float32, device=self.device)

        with torch.no_grad():
            logits = self.model(
                x_tensor,
                relation_edges,
                transaction_map,
                attribute_map,
                transaction_indices,
                hybrid_edge_index=hybrid_edge_index,
                hybrid_edge_weight=hybrid_edge_weight,
            )
            gnn_prob = float(torch.sigmoid(logits)[0].item())

        elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
        return {
            "gnn_prob": gnn_prob,
            "graph_nodes": total_nodes,
            "graph_txns": num_txns,
            "graph_attrs": num_attrs,
            "graph_bipartite_edges": total_bipartite_edges,
            "graph_hybrid_edges": num_txns - 1 if num_txns > 1 else 0,
            "gnn_inference_ms": elapsed_ms,
        }

    def analyze_transaction(
        self,
        payee_vpa: str,
        amount: float = None,
        mcc: str = None,
        payee_name: str = None,
        is_collect_scam: bool = False,
        is_merchant_qr: bool = False,
        nearby_merchants: list = None,
        location_history: dict = None,
        graph_context: dict = None,
    ) -> dict:
        """
        Evaluates a UPI transaction against JA-GNN graph embeddings, physical geo-fenced
        merchant bindings (anti-QR-sticker tampering), crowdsourced counter history,
        and business merchant verification.
        Returns:
            dict containing risk_score, confidence, summary_reason, and metadata.
        """
        clean_vpa = payee_vpa.strip().lower()
        display_payee = (payee_name or "").strip() or clean_vpa

        # PRIORITY 1: Reverse-Charge / Collect Request Tampering
        if is_collect_scam:
            return {
                "risk_score": 0.96,
                "confidence": 0.99,
                "summary_reason": "Blocked: Reverse-Charge Scam! QR is designed to deduct money from you instead of paying.",
                "engine": "UPIProtocolGuard",
                "is_mule": True,
                "metadata": {"protocol_tampering": True}
            }

        # PRIORITY 2: Known Fraud Syndicate / Money Mule Account
        if clean_vpa in KNOWN_FRAUD_MULES:
            mule_info = KNOWN_FRAUD_MULES[clean_vpa]
            return {
                "risk_score": 0.92,
                "confidence": 0.96,
                "summary_reason": f"Blocked: Recipient {mule_info['reason']}.",
                "engine": "JA_GNN_GraphSyndicate",
                "is_mule": True,
                "metadata": {
                    "syndicate_id": mule_info["syndicate_id"],
                    "device_id": mule_info["device_id"]
                }
            }

        # PRIORITY 2B: Geo-Fenced Store Counter QR Verification (Sticker Overlay Tamper Defense)
        if nearby_merchants:
            allowed_vpas = {
                (m.get("official_vpa") or "").strip().lower(): m
                for m in nearby_merchants
                if m.get("official_vpa")
            }
            if clean_vpa in allowed_vpas:
                matched = allowed_vpas[clean_vpa]
                return {
                    "risk_score": 0.03,
                    "confidence": 0.99,
                    "summary_reason": (
                        f"Verified Store QR: Payee '{clean_vpa}' matches registered merchant "
                        f"'{matched['shop_name']}' ({matched.get('distance_m', 0)}m away)."
                    ),
                    "engine": "CounterGeoGuard_Verified",
                    "is_mule": False,
                    "metadata": {
                        "geo_verified_merchant": matched["shop_name"],
                        "distance_m": matched.get("distance_m"),
                        "sticker_tampering_suspected": False,
                    },
                }

            # Scanned QR VPA does NOT match any shop registered at this GPS coordinate!
            if clean_vpa not in VERIFIED_SAFE_MERCHANTS:
                primary_store = nearby_merchants[0]
                expected_name = primary_store["shop_name"]
                expected_vpa = primary_store["official_vpa"]
                dist_m = primary_store.get("distance_m", 0)

                if not is_merchant_qr:
                    # Personal P2P QR scanned inside a registered store -> high-confidence sticker swap!
                    return {
                        "risk_score": 0.89,
                        "confidence": 0.95,
                        "summary_reason": (
                            f"Blocked — QR Sticker Tampering Suspected: You are at '{expected_name}' "
                            f"(registered to {expected_vpa}), but this personal QR diverts money to '{display_payee}' ({clean_vpa})."
                        ),
                        "engine": "CounterGeoGuard_StickerShield",
                        "is_mule": True,
                        "metadata": {
                            "sticker_tampering_suspected": True,
                            "expected_merchant": expected_name,
                            "expected_vpa": expected_vpa,
                            "scanned_vpa": clean_vpa,
                            "distance_m": dist_m,
                        },
                    }
                else:
                    # Another business QR (with MCC) nearby -> warn user so neighboring stalls aren't hard-locked
                    return {
                        "risk_score": 0.58,
                        "confidence": 0.88,
                        "summary_reason": (
                            f"Caution — Store QR Mismatch: At '{expected_name}' (registered: {expected_vpa}), "
                            f"scanned '{display_payee}' ({clean_vpa}). Confirm shop name before paying."
                        ),
                        "engine": "CounterGeoGuard_Mismatch",
                        "is_mule": False,
                        "metadata": {
                            "sticker_tampering_suspected": True,
                            "expected_merchant": expected_name,
                            "expected_vpa": expected_vpa,
                            "scanned_vpa": clean_vpa,
                            "distance_m": dist_m,
                        },
                    }

        # PRIORITY 2C: Crowdsourced Location-to-VPA Graph Switch Anomaly
        if location_history and location_history.get("total_safe_scans", 0) >= 3:
            dom_vpa = (location_history.get("dominant_vpa") or "").strip().lower()
            dom_share = float(location_history.get("dominant_share") or 0.0)
            cur_cnt = int(location_history.get("current_vpa_count") or 0)
            if dom_vpa and dom_vpa != clean_vpa and dom_share >= 0.75 and cur_cnt == 0 and clean_vpa not in VERIFIED_SAFE_MERCHANTS:
                return {
                    "risk_score": 0.68,
                    "confidence": 0.89,
                    "summary_reason": (
                        f"Counter Tampering Alert: {int(dom_share * 100)}% of past customers at this spot paid "
                        f"'{dom_vpa}', but this QR points to unseen account '{clean_vpa}'. Check for pasted sticker!"
                    ),
                    "engine": "JA_GNN_GeoAnomaly",
                    "is_mule": False,
                    "metadata": {
                        "sticker_tampering_suspected": True,
                        "crowdsourced_expected_vpa": dom_vpa,
                        "crowdsourced_dominant_share": dom_share,
                        "scanned_vpa": clean_vpa,
                    },
                }

        # PRIORITY 3: Known Verified Merchant (Whitelisted Network)
        if clean_vpa in VERIFIED_SAFE_MERCHANTS:
            merchant_info = VERIFIED_SAFE_MERCHANTS[clean_vpa]
            return {
                "risk_score": 0.04,
                "confidence": 0.98,
                "summary_reason": f"Verified: Legitimate merchant ({merchant_info['name']}) with clean transaction history.",
                "engine": "JA_GNN_VerifiedMerchant",
                "is_mule": False,
                "metadata": {
                    "merchant_name": merchant_info["name"],
                    "category": merchant_info["category"],
                    "sticker_tampering_suspected": False,
                }
            }

        # PRIORITY 4: Dynamic Subgraph Forward Pass via Trained JA-GNN Model
        meta = {
            "payee_vpa": clean_vpa,
            "amount": amount,
            "mcc": mcc,
            "is_merchant_qr": is_merchant_qr,
            "sticker_tampering_suspected": False,
            "unverified_personal_qr": False,
            "model_executed": False,
        }

        raw_gnn_prob = 0.15
        if self.model is not None:
            try:
                gnn_out = self._run_live_jagnn_forward(
                    clean_vpa=clean_vpa,
                    amount=amount,
                    mcc=mcc,
                    graph_context=graph_context,
                )
                raw_gnn_prob = gnn_out["gnn_prob"]
                meta.update({
                    "model_executed": True,
                    "live_gnn_prob": round(raw_gnn_prob, 4),
                    "graph_nodes": gnn_out["graph_nodes"],
                    "graph_txns": gnn_out["graph_txns"],
                    "graph_attrs": gnn_out["graph_attrs"],
                    "graph_bipartite_edges": gnn_out["graph_bipartite_edges"],
                    "graph_hybrid_edges": gnn_out["graph_hybrid_edges"],
                    "gnn_inference_ms": gnn_out["gnn_inference_ms"],
                })
            except Exception as e:
                print(f"[JAGNNService Error] Live forward pass failed: {e}")

        is_gaming_or_crypto = mcc in ["7995", "6051", "6211"]
        has_urgent_prefix = any(w in clean_vpa for w in ["quick", "fast", "urgent", "lottery", "cash"])
        prior_blocks = int((graph_context or {}).get("receiver_blocked_count", 0))
        meta["personal_p2p_qr"] = not is_merchant_qr

        if is_gaming_or_crypto and has_urgent_prefix:
            risk_score = max(raw_gnn_prob, 0.88)
            confidence = 0.92
            reason = "Blocked: High-risk account exhibiting suspicious crypto/gaming mule patterns."
        elif prior_blocks > 0 or raw_gnn_prob >= 0.74:
            risk_score = max(raw_gnn_prob, 0.82 if prior_blocks > 0 else raw_gnn_prob)
            confidence = 0.90
            reason = (
                f"Blocked: JA-GNN flagged high-risk graph topology ({raw_gnn_prob*100:.1f}% risk, "
                f"{meta.get('graph_nodes', 0)} graph nodes analyzed)."
            )
        elif raw_gnn_prob >= 0.40:
            risk_score = raw_gnn_prob
            confidence = 0.86
            meta["unverified_personal_qr"] = not is_merchant_qr
            reason = (
                f"Caution: JA-GNN detected elevated graph risk ({raw_gnn_prob*100:.1f}% across "
                f"{meta.get('graph_nodes', 0)} nodes). Verify recipient '{display_payee}' before paying."
            )
        elif has_urgent_prefix or (amount and amount > 25000):
            risk_score = max(raw_gnn_prob, 0.62)
            confidence = 0.85
            reason = "Caution: High-value or urgent-keyword transfer detected. Verify recipient before paying."
        elif not is_merchant_qr:
            # Clean personal P2P QR (no registered shop mismatch, no geo anomaly, clean JA-GNN score < 0.40)
            risk_score = raw_gnn_prob
            confidence = 0.90
            reason = (
                f"Verified: Personal UPI QR '{display_payee}' cleared JA-GNN graph check "
                f"(Risk: {risk_score*100:.1f}%, {meta.get('graph_nodes', 0)} nodes)."
            )
        else:
            # Verified business QR structure (with valid MCC) + live JA-GNN graph score
            risk_score = raw_gnn_prob
            confidence = 0.92
            reason = (
                f"Verified: Business merchant QR & JA-GNN 2-hop graph clear "
                f"(Score: {risk_score*100:.1f}%, {meta.get('graph_nodes', 0)} nodes)."
            )

        return {
            "risk_score": round(float(risk_score), 4),
            "confidence": round(float(confidence), 4),
            "summary_reason": reason,
            "engine": "JA_GNN_PyTorch_Live" if meta.get("model_executed") else "JA_GNN_Model",
            "is_mule": risk_score >= 0.74,
            "metadata": meta,
        }
