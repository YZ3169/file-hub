import re

from ..errors import PermanentIngestError
from .base import MAX_EXTRACTED_CHARS, DocumentParser, ParsedSegment

_HEADING_RE = re.compile(r"^(#{1,6})\s+(.+?)\s*#*$")
_MAX_CONTROL_CHAR_RATIO = 0.10


def _decode_bytes(data: bytes) -> str:
    for enc in ("utf-8-sig", "utf-8", "gb18030"):
        try:
            return data.decode(enc)
        except UnicodeDecodeError:
            continue
    return data.decode("utf-8", errors="replace")


def _check_text_safety(data: bytes, text: str, file_name: str, max_chars: int) -> None:
    if b"\x00" in data:
        raise PermanentIngestError(f"检测到二进制文件（包含 NUL 字节），拒绝按纯文本解析: {file_name}")
    if len(text) > max_chars:
        raise PermanentIngestError(f"文本长度超过上限 ({max_chars} 字符): {file_name}")
    if text:
        ctrl_count = sum(
            1
            for ch in text
            if (ord(ch) < 32 and ch not in ("\n", "\r", "\t", "\f", "\v")) or ch == "\ufffd"
        )
        if (ctrl_count / len(text)) > _MAX_CONTROL_CHAR_RATIO:
            raise PermanentIngestError(
                f"检测到过高比例控制字符或非文本字节，拒绝按纯文本解析: {file_name}"
            )


class PlainTextParser(DocumentParser):
    max_chars: int = MAX_EXTRACTED_CHARS

    def parse(self, data: bytes, file_name: str) -> list[ParsedSegment]:
        if b"\x00" in data:
            raise PermanentIngestError(f"检测到二进制文件（包含 NUL 字节），拒绝按纯文本解析: {file_name}")
        text = _decode_bytes(data).replace("\r\n", "\n").replace("\r", "\n")
        _check_text_safety(data, text, file_name, self.max_chars)
        ext = file_name.rsplit(".", 1)[-1].lower() if "." in file_name else ""
        if ext in ("md", "markdown"):
            return _parse_markdown(text)
        stripped = text.strip()
        return [ParsedSegment(text=stripped)] if stripped else []


def _parse_markdown(text: str) -> list[ParsedSegment]:
    segments: list[ParsedSegment] = []
    heading_stack: list[tuple[int, str]] = []
    buf: list[str] = []
    in_fence = False

    def flush() -> None:
        content = "\n".join(buf).strip()
        buf.clear()
        if content:
            path = " > ".join(h for _, h in heading_stack)
            segments.append(ParsedSegment(text=content, heading_path=path))

    for line in text.split("\n"):
        if line.strip().startswith("```"):
            in_fence = not in_fence
            buf.append(line)
            continue
        if not in_fence:
            m = _HEADING_RE.match(line)
            if m:
                flush()
                level = len(m.group(1))
                title = m.group(2).strip()
                while heading_stack and heading_stack[-1][0] >= level:
                    heading_stack.pop()
                heading_stack.append((level, title))
                buf.append(line)
                continue
        buf.append(line)
    flush()
    return segments
