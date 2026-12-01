import asyncio
import logging
import httpx

from .base import DocumentParser, ExternalHttpParser, ParsedSegment, validate_zip_archive
from .docx import DocxParser
from .pdf import PdfParser
from .pptx import PptxParser
from .text import PlainTextParser
from .xlsx import XlsxParser

logger = logging.getLogger(__name__)

_TEXT_PARSER = PlainTextParser()
_PDF_PARSER = PdfParser()
_DOCX_PARSER = DocxParser()
_XLSX_PARSER = XlsxParser()
_PPTX_PARSER = PptxParser()


def detect_parser_type(file_name: str) -> str:
    """根据文件名后缀返回规范化的解析器类型标识，用于内容缓存隔离。"""
    ext = file_name.rsplit(".", 1)[-1].lower() if "." in (file_name or "") else ""
    if ext == "pdf":
        return "pdf"
    if ext == "docx":
        return "docx"
    if ext == "xlsx":
        return "xlsx"
    if ext == "pptx":
        return "pptx"
    if ext in ("md", "markdown"):
        return "markdown"
    return "text"


def _parse_local(data: bytes, file_name: str) -> list[ParsedSegment]:
    parser_type = detect_parser_type(file_name)
    if parser_type == "pdf":
        return _PDF_PARSER.parse(data, file_name)
    if parser_type == "docx":
        return _DOCX_PARSER.parse(data, file_name)
    if parser_type == "xlsx":
        return _XLSX_PARSER.parse(data, file_name)
    if parser_type == "pptx":
        return _PPTX_PARSER.parse(data, file_name)
    return _TEXT_PARSER.parse(data, file_name)


def parse_document(data: bytes, file_name: str, external_parser_url: str = "") -> list[ParsedSegment]:
    parser_type = detect_parser_type(file_name)
    if external_parser_url and parser_type == "pdf":
        try:
            ext_segments = ExternalHttpParser(external_parser_url).parse(data, file_name)
            if ext_segments:
                return ext_segments
        except Exception as exc:
            logger.warning("外部文档解析网关调用失败，回退至本地解析 (%s): %s", file_name, exc)

    return _parse_local(data, file_name)


async def parse_document_async(
    data: bytes,
    file_name: str,
    external_parser_url: str = "",
    http_client: httpx.AsyncClient | None = None,
) -> list[ParsedSegment]:
    """异步文档解析：外部网关采用异步 HTTP，本地 CPU 密集解析放入线程池执行避免阻塞事件循环。"""
    parser_type = detect_parser_type(file_name)
    if external_parser_url and parser_type == "pdf":
        try:
            ext_segments = await ExternalHttpParser(
                external_parser_url, http_client=http_client
            ).parse_async(data, file_name)
            if ext_segments:
                return ext_segments
        except Exception as exc:
            logger.warning("外部文档解析网关调用失败，回退至本地解析 (%s): %s", file_name, exc)

    return await asyncio.to_thread(_parse_local, data, file_name)


__all__ = [
    "DocumentParser",
    "ExternalHttpParser",
    "ParsedSegment",
    "detect_parser_type",
    "parse_document",
    "parse_document_async",
    "validate_zip_archive",
]
