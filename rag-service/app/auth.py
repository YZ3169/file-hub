import secrets
from fastapi import Header, HTTPException, Request, status

PLACEHOLDER_INTERNAL_SECRETS = frozenset({"change-me-local-secret"})


def is_valid_internal_secret(secret: str | None) -> bool:
    cleaned = (secret or "").strip()
    return bool(cleaned) and cleaned.lower() not in PLACEHOLDER_INTERNAL_SECRETS


def verify_internal_secret(
    request: Request,
    x_rag_internal_secret: str | None = Header(default=None, alias="X-Rag-Internal-Secret"),
) -> None:
    expected = (getattr(request.app.state.settings, "rag_internal_secret", "") or "").strip()
    if not is_valid_internal_secret(expected):
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="RAG_INTERNAL_SECRET is not configured",
        )
    if not x_rag_internal_secret or not secrets.compare_digest(x_rag_internal_secret, expected):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid X-Rag-Internal-Secret",
        )
