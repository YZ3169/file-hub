import io
from pptx import Presentation
from pptx.exc import PackageNotFoundError

from ..errors import PermanentIngestError
from .base import MAX_EXTRACTED_CHARS, DocumentParser, ParsedSegment, validate_zip_archive


class PptxParser(DocumentParser):
    max_chars: int = MAX_EXTRACTED_CHARS

    def parse(self, data: bytes, file_name: str) -> list[ParsedSegment]:
        validate_zip_archive(data, file_name)
        try:
            prs = Presentation(io.BytesIO(data))
        except (PackageNotFoundError, ValueError, KeyError, OSError) as exc:
            raise PermanentIngestError(f"PPTX 文件损坏或格式无效 ({file_name}): {exc}") from exc

        segments: list[ParsedSegment] = []
        total_chars = 0
        for idx, slide in enumerate(prs.slides, start=1):
            parts: list[str] = []
            title = ""
            if slide.shapes.title and slide.shapes.title.text:
                title = slide.shapes.title.text.strip()
            for shape in slide.shapes:
                if shape.has_text_frame:
                    text = shape.text_frame.text.strip()
                    if text:
                        parts.append(text)
                elif shape.has_table:
                    for row in shape.table.rows:
                        cells = [c.text.strip().replace("\n", " ") for c in row.cells]
                        if any(cells):
                            parts.append(" | ".join(cells))
            if slide.has_notes_slide and slide.notes_slide.notes_text_frame:
                notes = slide.notes_slide.notes_text_frame.text.strip()
                if notes:
                    parts.append("[备注] " + notes)
            content = "\n".join(parts).strip()
            if content:
                total_chars += len(content)
                if total_chars > self.max_chars:
                    raise PermanentIngestError(
                        f"PPTX 提取文本超过上限 ({self.max_chars} 字符): {file_name}"
                    )
                segments.append(ParsedSegment(text=content, page_no=idx, heading_path=title))
        return segments
