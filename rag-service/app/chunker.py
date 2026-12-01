from dataclasses import dataclass
from .parsers.base import ParsedSegment


@dataclass(slots=True)
class ChunkItem:
    chunk_index: int
    content: str
    page_no: int | None
    heading_path: str


def split_segments(
    segments: list[ParsedSegment],
    chunk_size: int = 600,
    chunk_overlap: int = 100,
) -> list[ChunkItem]:
    chunks: list[ChunkItem] = []
    idx = 0
    safe_size = max(120, chunk_size)
    safe_overlap = max(0, min(chunk_overlap, safe_size // 2))

    for seg in segments:
        pieces = _split_text(seg.text, safe_size, safe_overlap)
        for piece in pieces:
            cleaned = piece.strip()
            if not cleaned:
                continue
            chunks.append(
                ChunkItem(
                    chunk_index=idx,
                    content=cleaned,
                    page_no=seg.page_no,
                    heading_path=seg.heading_path or "",
                )
            )
            idx += 1
    return chunks


def _split_text(text: str, chunk_size: int, chunk_overlap: int) -> list[str]:
    text = text.strip()
    if not text:
        return []
    if len(text) <= chunk_size:
        return [text]

    paragraphs = [p.strip() for p in text.split("\n\n") if p.strip()]
    merged: list[str] = []
    current = ""

    for para in paragraphs:
        if len(para) > chunk_size:
            if current:
                merged.append(current)
                current = ""
            merged.extend(_window_split(para, chunk_size, chunk_overlap))
            continue
        candidate = para if not current else f"{current}\n\n{para}"
        if len(candidate) <= chunk_size:
            current = candidate
        else:
            merged.append(current)
            if chunk_overlap > 0 and len(current) > chunk_overlap:
                tail = current[-chunk_overlap:].lstrip()
                candidate_with_tail = f"{tail}\n\n{para}" if tail else para
                current = candidate_with_tail if len(candidate_with_tail) <= chunk_size else para
            else:
                current = para
    if current:
        merged.append(current)
    return merged


def _window_split(text: str, chunk_size: int, chunk_overlap: int) -> list[str]:
    out: list[str] = []
    start = 0
    step = max(1, chunk_size - chunk_overlap)
    while start < len(text):
        end = min(len(text), start + chunk_size)
        if end < len(text):
            # 尽量在换行、句号或空格处断开
            window = text[start:end]
            for sep in ("\n", "。", ".", "！", "!", "？", "?", "；", ";", " "):
                pos = window.rfind(sep)
                if pos > chunk_size // 2:
                    end = start + pos + 1
                    break
        piece = text[start:end].strip()
        if piece:
            out.append(piece)
        if end >= len(text):
            break
        start = max(start + 1, end - chunk_overlap) if end - start > chunk_overlap else start + step
    return out
