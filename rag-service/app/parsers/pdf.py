import io
from pypdf import PdfReader
from pypdf.errors import PdfReadError, PyPdfError

from ..errors import PermanentIngestError
from .base import MAX_EXTRACTED_CHARS, DocumentParser, ParsedSegment

MAX_PDF_PAGES = 1000


class PdfParser(DocumentParser):
    max_pages: int = MAX_PDF_PAGES
    max_chars: int = MAX_EXTRACTED_CHARS

    def parse(self, data: bytes, file_name: str) -> list[ParsedSegment]:
        try:
            reader = PdfReader(io.BytesIO(data))
        except (PdfReadError, PyPdfError, ValueError, OSError) as exc:
            raise PermanentIngestError(f"PDF 文件损坏或无法读取 ({file_name}): {exc}") from exc

        if reader.is_encrypted:
            try:
                decrypted = reader.decrypt("")
            except Exception as exc:
                raise PermanentIngestError(f"加密 PDF 无法解密 ({file_name}): {exc}") from exc
            if not decrypted:
                raise PermanentIngestError(f"加密 PDF 受密码保护，无法索引 ({file_name})")

        try:
            page_count = len(reader.pages)
        except Exception as exc:
            raise PermanentIngestError(f"PDF 页表损坏 ({file_name}): {exc}") from exc

        if page_count > self.max_pages:
            raise PermanentIngestError(
                f"PDF 页数超过上限 ({page_count} > {self.max_pages}): {file_name}"
            )

        segments: list[ParsedSegment] = []
        total_chars = 0
        for idx, page in enumerate(reader.pages, start=1):
            try:
                raw = page.extract_text() or ""
            except (PdfReadError, PyPdfError, ValueError, KeyError, TypeError) as exc:
                raise PermanentIngestError(f"PDF 第 {idx} 页内容损坏 ({file_name}): {exc}") from exc
            cleaned = "\n".join(line.rstrip() for line in raw.splitlines()).strip()
            if cleaned:
                total_chars += len(cleaned)
                if total_chars > self.max_chars:
                    raise PermanentIngestError(
                        f"PDF 提取文本超过上限 ({self.max_chars} 字符): {file_name}"
                    )
                segments.append(ParsedSegment(text=cleaned, page_no=idx))
        return segments
