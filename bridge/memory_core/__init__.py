"""
orbita_memory - Isolated Long-Term Memory Package for Órbita IDE
Pure-Python deterministic embeddings + SQLite FTS5 (BM25) + In-Engine Vector Sim (RRF).
"""

from .embeddings import (
    DEFAULT_DIMENSION,
    blob_cosine_similarity,
    blob_to_vector,
    cosine_similarity,
    generate_embedding,
    vector_to_blob,
)
from .engine import OrbitaMemoryEngine
from .server import OrbitaMemoryMCPServer

__version__ = "1.0.0"
__all__ = [
    "OrbitaMemoryEngine",
    "OrbitaMemoryMCPServer",
    "generate_embedding",
    "cosine_similarity",
    "blob_cosine_similarity",
    "vector_to_blob",
    "blob_to_vector",
    "DEFAULT_DIMENSION",
]
