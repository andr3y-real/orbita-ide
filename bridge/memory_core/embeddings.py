"""
Lightweight, deterministic pure-Python embedding generator.
Requires zero external C/ML dependencies (no PyTorch, NumPy, or ONNX).
Uses multi-level n-gram feature hashing (word + character boundary n-grams)
with Murmur-style signed projections and L2 normalization.
"""

import hashlib
import math
import re
import struct
import unicodedata
from typing import List, Tuple

DEFAULT_DIMENSION = 128

_WORD_SPLIT_REGEX = re.compile(r"[\w']+|[^\w\s]", re.UNICODE)


def normalize_text(text: str) -> str:
    """Normalize text into NFKC lowercase with normalized whitespace."""
    if not text:
        return ""
    text = unicodedata.normalize("NFKC", text)
    return text.lower().strip()


def strip_accents(text: str) -> str:
    """Remove diacritics/accents for robust cross-lingual and colloquial matching."""
    return "".join(
        c
        for c in unicodedata.normalize("NFD", text)
        if unicodedata.category(c) != "Mn"
    )


def extract_features(text: str) -> List[Tuple[str, float]]:
    """
    Extract multi-scale textual features:
    - Word unigrams (raw + stripped accents, weight 1.5)
    - Word bigrams & skip-grams within distance 2 (weight 2.0 / 1.2)
    - Character boundary n-grams (3, 4, 5-grams with ^ and $ anchors, weight 0.8)
    """
    norm_text = normalize_text(text)
    if not norm_text:
        return []

    tokens = _WORD_SPLIT_REGEX.findall(norm_text)
    features: List[Tuple[str, float]] = []

    words_only = [t for t in tokens if t.isalnum()]

    # 1. Word unigrams (both raw and accent-folded)
    for word in words_only:
        features.append((f"w:{word}", 1.5))
        clean_word = strip_accents(word)
        if clean_word != word:
            features.append((f"w:{clean_word}", 1.5))

        # Character boundary n-grams
        anchored = f"^{clean_word}$"
        length = len(anchored)
        for n in (3, 4, 5):
            if length >= n:
                for j in range(length - n + 1):
                    ngram = anchored[j : j + n]
                    features.append((f"c{n}:{ngram}", 0.8))

    # 2. Word bigrams and skip-grams (distance 1 and 2)
    num_words = len(words_only)
    for i in range(num_words):
        for j in range(i + 1, min(i + 3, num_words)):
            w1 = strip_accents(words_only[i])
            w2 = strip_accents(words_only[j])
            dist = j - i
            weight = 2.0 if dist == 1 else 1.2
            prefix = "wb" if dist == 1 else "sg"
            features.append((f"{prefix}:{w1}_{w2}", weight))

    return features



def generate_embedding(text: str, dim: int = DEFAULT_DIMENSION) -> List[float]:
    """
    Generate a deterministic dense unit float vector of length `dim`
    using signed feature hashing and L2 normalization.
    """
    if not text or not text.strip():
        return [0.0] * dim

    features = extract_features(text)
    if not features:
        return [0.0] * dim

    vec = [0.0] * dim

    for feature_str, weight in features:
        # Use SHA-256 for uniform hash distribution
        digest = hashlib.sha256(feature_str.encode("utf-8")).digest()
        # First 4 bytes determine bucket index
        bucket = int.from_bytes(digest[:4], byteorder="big") % dim
        # 5th byte determines sign projection (+1 or -1) to reduce variance
        sign = 1.0 if (digest[4] & 1) == 0 else -1.0
        vec[bucket] += sign * weight

    # Apply sublinear damping (sign * sqrt(abs(x)))
    vec = [math.copysign(math.sqrt(abs(v)), v) for v in vec]

    # L2 normalize
    norm_sq = sum(v * v for v in vec)
    if norm_sq > 1e-12:
        norm = math.sqrt(norm_sq)
        return [float(v / norm) for v in vec]
    return [0.0] * dim


def vector_to_blob(vec: List[float]) -> bytes:
    """Pack float vector to binary IEEE 754 float32 bytes for SQLite BLOB storage."""
    return struct.pack(f"{len(vec)}f", *vec)


def blob_to_vector(blob: bytes) -> List[float]:
    """Unpack binary IEEE 754 float32 bytes back into float vector."""
    if not blob:
        return []
    count = len(blob) // 4
    return list(struct.unpack(f"{count}f", blob))


def cosine_similarity(v1: List[float], v2: List[float]) -> float:
    """
    Compute cosine similarity between two float vectors.
    If vectors are already L2 normalized, this is the dot product.
    Clamped to [-1.0, 1.0].
    """
    if not v1 or not v2 or len(v1) != len(v2):
        return 0.0

    dot = sum(a * b for a, b in zip(v1, v2))
    norm1 = math.sqrt(sum(a * a for a in v1))
    norm2 = math.sqrt(sum(b * b for b in v2))

    if norm1 < 1e-12 or norm2 < 1e-12:
        return 0.0

    sim = dot / (norm1 * norm2)
    return max(-1.0, min(1.0, float(sim)))


def blob_cosine_similarity(blob1: bytes, blob2: bytes) -> float:
    """
    Directly compute cosine similarity between two packed float32 BLOBs.
    Optimized for SQLite registered function callback.
    """
    if not blob1 or not blob2 or len(blob1) != len(blob2):
        return 0.0

    count = len(blob1) // 4
    v1 = struct.unpack(f"{count}f", blob1)
    v2 = struct.unpack(f"{count}f", blob2)

    dot = 0.0
    norm1_sq = 0.0
    norm2_sq = 0.0

    for a, b in zip(v1, v2):
        dot += a * b
        norm1_sq += a * a
        norm2_sq += b * b

    if norm1_sq < 1e-12 or norm2_sq < 1e-12:
        return 0.0

    sim = dot / (math.sqrt(norm1_sq) * math.sqrt(norm2_sq))
    return max(-1.0, min(1.0, float(sim)))
