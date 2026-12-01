import io
from docx import Document
from docx.opc.exceptions import PackageNotFoundError
from docx.oxml.table import CT_Tbl
from docx.oxml.text.paragraph import CT_P
from docx.table import Table
from docx.text.paragraph import Paragraph

from ..errors import PermanentIngestError
from .base import MAX_EXTRACTED_CHARS, DocumentParser, ParsedSegment, validate_zip_archive


class DocxParser(DocumentParser):
    max_chars: int = MAX_EXTRACTED_CHARS

    def parse(self, data: bytes, file_name: str) -> list[ParsedSegment]:
        validate_zip_archive(data, file_name)
        try:
            doc = Document(io.BytesIO(data))
        except (PackageNotFoundError, ValueError, KeyError, OSError) as exc:
            raise PermanentIngestError(f"DOCX 文件损坏或格式无效 ({file_name}): {exc}") from exc

        segments: list[ParsedSegment] = []
        heading_stack: list[tuple[int, str]] = []
        buf: list[str] = []
        total_chars = 0

        def flush() -> None:
            nonlocal total_chars
            content = "\n".join(buf).strip()
            buf.clear()
            if content:
                total_chars += len(content)
                if total_chars > self.max_chars:
                    raise PermanentIngestError(
                        f"DOCX 提取文本超过上限 ({self.max_chars} 字符): {file_name}"
                    )
                segments.append(
                    ParsedSegment(text=content, heading_path=" > ".join(h for _, h in heading_stack))
                )

        for child in doc.element.body.iterchildren():
            if isinstance(child, CT_P):
                para = Paragraph(child, doc)
                text = para.text.strip()
                if not text:
                    continue
                style_name = (para.style.name or "") if para.style else ""
                if style_name.lower().startswith("heading"):
                    flush()
                    level = _extract_heading_level(style_name)
                    while heading_stack and heading_stack[-1][0] >= level:
                        heading_stack.pop()
                    heading_stack.append((level, text))
                buf.append(text)
            elif isinstance(child, CT_Tbl):
                tbl = Table(child, doc)
                rows_text = []
                for row in tbl.rows:
                    cells = [c.text.strip().replace("\n", " ") for c in row.cells]
                    if any(cells):
                        rows_text.append(" | ".join(cells))
                if rows_text:
                    buf.append("\n".join(rows_text))
        flush()
        return segments


def _extract_heading_level(style_name: str) -> int:
    for ch in style_name:
        if ch.isdigit():
            return int(ch)
    return 1
