from abc import ABC, abstractmethod
from dataclasses import dataclass
import io
import zipfile
import httpx

from ..errors import PermanentIngestError

MAX_EXTRACTED_CHARS = 5_000_000
ZIP_MAX_ENTRIES = 2000
ZIP_MAX_SINGLE_FILE_BYTES = 50 * 1024 * 1024
ZIP_MAX_TOTAL_BYTES = 100 * 1024 * 1024
ZIP_MAX_COMPRESSION_RATIO = 100.0
_ZIP_RATIO_MIN_SINGLE_BYTES = 64 * 1024
_ZIP_RATIO_MIN_TOTAL_BYTES = 1024 * 1024
_XML_SUFFIXES = (".xml", ".rels")
_XML_DANGEROUS_TOKENS = (b"<!ENTITY", b"<!DOCTYPE")

try:
    import defusedxml  # type: ignore[import-untyped]  # noqa: F401

    HAS_DEFUSEDXML = True
except ImportError:
    HAS_DEFUSEDXML = False


def validate_zip_archive(
    data: bytes,
    file_name: str = "",
    *,
    max_entries: int = ZIP_MAX_ENTRIES,
    max_single_file_bytes: int = ZIP_MAX_SINGLE_FILE_BYTES,
    max_total_bytes: int = ZIP_MAX_TOTAL_BYTES,
    max_compression_ratio: float = ZIP_MAX_COMPRESSION_RATIO,
) -> None:
    """Office (DOCX/XLSX/PPTX) ZIP 容器安全预检：拦截损坏包、ZIP 炸弹与恶意 XML 实体声明。"""
    try:
        zf = zipfile.ZipFile(io.BytesIO(data))
    except (zipfile.BadZipFile, OSError, ValueError) as exc:
        raise PermanentIngestError(f"ZIP 容器损坏或格式无效 ({file_name}): {exc}") from exc

    with zf:
        infos = zf.infolist()
        if len(infos) > max_entries:
            raise PermanentIngestError(
                f"ZIP 条目数量超过上限 ({len(infos)} > {max_entries}): {file_name}"
            )

        total_uncompressed = 0
        total_compressed = 0
        for info in infos:
            if info.file_size > max_single_file_bytes:
                raise PermanentIngestError(
                    f"ZIP 单文件解压体积超过上限 ({info.file_size} > {max_single_file_bytes}): {info.filename}"
                )
            total_uncompressed += info.file_size
            total_compressed += info.compress_size
            if total_uncompressed > max_total_bytes:
                raise PermanentIngestError(
                    f"ZIP 总解压体积超过上限 ({total_uncompressed} > {max_total_bytes}): {file_name}"
                )
            if info.file_size >= _ZIP_RATIO_MIN_SINGLE_BYTES:
                if info.compress_size <= 0:
                    raise PermanentIngestError(f"检测到异常压缩比 (ZIP 炸弹): {info.filename}")
                ratio = info.file_size / info.compress_size
                if ratio > max_compression_ratio:
                    raise PermanentIngestError(
                        f"ZIP 单文件压缩比超过上限 ({ratio:.1f} > {max_compression_ratio}): {info.filename}"
                    )

        if total_uncompressed >= _ZIP_RATIO_MIN_TOTAL_BYTES:
            ratio = total_uncompressed / max(total_compressed, 1)
            if ratio > max_compression_ratio:
                raise PermanentIngestError(
                    f"ZIP 总压缩比超过上限 ({ratio:.1f} > {max_compression_ratio}): {file_name}"
                )

        # 轻量 XML 实体/DTD 声明防线（即使运行环境未安装 defusedxml 也可拦截 XXE/Billion Laughs）
        for info in infos:
            lower_name = info.filename.lower()
            if lower_name.endswith(_XML_SUFFIXES) and 0 < info.file_size <= 5 * 1024 * 1024:
                try:
                    with zf.open(info, "r") as member:
                        head = member.read(4096)
                except (zipfile.BadZipFile, RuntimeError, OSError) as exc:
                    raise PermanentIngestError(f"ZIP 条目读取失败 ({info.filename}): {exc}") from exc
                upper_head = head.upper()
                if any(tok in upper_head for tok in _XML_DANGEROUS_TOKENS):
                    raise PermanentIngestError(f"检测到非法 XML DTD/ENTITY 声明: {info.filename}")


@dataclass(slots=True)
class ParsedSegment:
    text: str
    page_no: int | None = None
    heading_path: str = ""


class DocumentParser(ABC):
    @abstractmethod
    def parse(self, data: bytes, file_name: str) -> list[ParsedSegment]:
        raise NotImplementedError


def _parse_external_payload(payload: dict) -> list[ParsedSegment]:
    segments: list[ParsedSegment] = []
    total_chars = 0
    for item in payload.get("segments", []):
        text = (item.get("text") or "").strip()
        if text:
            total_chars += len(text)
            if total_chars > MAX_EXTRACTED_CHARS:
                raise PermanentIngestError(f"外部解析文本超过上限 ({MAX_EXTRACTED_CHARS} 字符)")
            segments.append(
                ParsedSegment(
                    text=text,
                    page_no=item.get("pageNo") or item.get("page_no"),
                    heading_path=item.get("heading") or item.get("heading_path") or "",
                )
            )
    if not segments and isinstance(payload.get("markdown"), str) and payload["markdown"].strip():
        md_text = payload["markdown"].strip()
        if len(md_text) > MAX_EXTRACTED_CHARS:
            raise PermanentIngestError(f"外部解析文本超过上限 ({MAX_EXTRACTED_CHARS} 字符)")
        segments.append(ParsedSegment(text=md_text))
    return segments


class ExternalHttpParser(DocumentParser):
    """预留的外部 OCR / 复杂版面解析网关客户端（兼容 MinerU / Docling 适配服务）。"""

    def __init__(
        self,
        endpoint_url: str,
        timeout: float = 60.0,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self.endpoint_url = endpoint_url.strip()
        self.timeout = timeout
        self._http_client = http_client

    def _httpx_timeout(self) -> httpx.Timeout:
        return httpx.Timeout(connect=10.0, read=self.timeout, write=30.0, pool=10.0)

    def parse(self, data: bytes, file_name: str) -> list[ParsedSegment]:
        if not self.endpoint_url:
            return []
        with httpx.Client(timeout=self._httpx_timeout()) as client:
            resp = client.post(
                self.endpoint_url,
                files={"file": (file_name, data)},
            )
            resp.raise_for_status()
            payload = resp.json()
        return _parse_external_payload(payload)

    async def parse_async(self, data: bytes, file_name: str) -> list[ParsedSegment]:
        if not self.endpoint_url:
            return []
        if self._http_client is not None:
            resp = await self._http_client.post(
                self.endpoint_url,
                files={"file": (file_name, data)},
                timeout=self._httpx_timeout(),
            )
            resp.raise_for_status()
            payload = resp.json()
            return _parse_external_payload(payload)

        async with httpx.AsyncClient(timeout=self._httpx_timeout()) as client:
            resp = await client.post(
                self.endpoint_url,
                files={"file": (file_name, data)},
            )
            resp.raise_for_status()
            payload = resp.json()
        return _parse_external_payload(payload)
