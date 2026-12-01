from typing import Any, Literal
from pydantic import BaseModel, Field


class RagEventItem(BaseModel):
    id: int | None = None
    eventType: str
    kbId: str
    fileId: str | None = None
    fileHash: str | None = None
    payload: dict[str, Any] = Field(default_factory=dict)


class RagEventsBatchRequest(BaseModel):
    events: list[RagEventItem] = Field(default_factory=list, max_length=200)


class SearchRequest(BaseModel):
    query: str = Field(min_length=1, max_length=8000)
    kb_ids: list[str] = Field(default_factory=list, max_length=50)
    top_k: int = Field(default=6, ge=1, le=50)


class SearchHit(BaseModel):
    index: int
    kbId: str
    fileId: str
    fileName: str
    relativePath: str = ""
    pageNo: int | None = None
    heading: str = ""
    snippet: str
    score: float
    retrievalMode: str = "HYBRID"


class SearchResponse(BaseModel):
    hits: list[SearchHit] = Field(default_factory=list)
    retrievalMode: str = "HYBRID"


class ChatHistoryItem(BaseModel):
    role: Literal["user", "assistant"]
    content: str = Field(max_length=8000)


class ChatStreamRequest(BaseModel):
    query: str = Field(min_length=1, max_length=8000)
    kb_ids: list[str] = Field(default_factory=list, max_length=50)
    strict_mode: bool = True
    top_k: int = Field(default=6, ge=1, le=50)
    history: list[ChatHistoryItem] = Field(default_factory=list, max_length=20)
