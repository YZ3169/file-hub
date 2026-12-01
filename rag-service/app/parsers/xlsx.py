import io
from openpyxl import load_workbook
from openpyxl.utils.exceptions import InvalidFileException

from ..errors import PermanentIngestError
from .base import MAX_EXTRACTED_CHARS, DocumentParser, ParsedSegment, validate_zip_archive

XLSX_MAX_ROWS_PER_SHEET = 50_000
XLSX_MAX_COLS_PER_ROW = 200
XLSX_MAX_NON_EMPTY_CELLS = 200_000


class XlsxParser(DocumentParser):
    max_rows_per_sheet: int = XLSX_MAX_ROWS_PER_SHEET
    max_cols_per_row: int = XLSX_MAX_COLS_PER_ROW
    max_non_empty_cells: int = XLSX_MAX_NON_EMPTY_CELLS
    max_chars: int = MAX_EXTRACTED_CHARS

    def parse(self, data: bytes, file_name: str) -> list[ParsedSegment]:
        validate_zip_archive(data, file_name)
        try:
            wb = load_workbook(io.BytesIO(data), read_only=True, data_only=True)
        except (InvalidFileException, ValueError, KeyError, OSError) as exc:
            raise PermanentIngestError(f"XLSX 文件损坏或格式无效 ({file_name}): {exc}") from exc

        segments: list[ParsedSegment] = []
        total_non_empty_cells = 0
        total_chars = 0
        try:
            for sheet in wb.worksheets:
                if total_non_empty_cells >= self.max_non_empty_cells or total_chars >= self.max_chars:
                    break
                lines: list[str] = []
                row_count = 0
                for row in sheet.iter_rows(
                    max_row=self.max_rows_per_sheet,
                    max_col=self.max_cols_per_row,
                    values_only=True,
                ):
                    row_count += 1
                    if row_count > self.max_rows_per_sheet:
                        break
                    sliced = row[: self.max_cols_per_row]
                    vals = ["" if v is None else str(v).strip() for v in sliced]
                    non_empty = sum(1 for v in vals if v)
                    if non_empty == 0:
                        continue
                    total_non_empty_cells += non_empty
                    line = " | ".join(vals)
                    total_chars += len(line) + 1
                    lines.append(line)
                    if (
                        total_non_empty_cells >= self.max_non_empty_cells
                        or total_chars >= self.max_chars
                    ):
                        break
                if lines:
                    segments.append(ParsedSegment(text="\n".join(lines), heading_path=sheet.title))
        except PermanentIngestError:
            raise
        except Exception as exc:
            raise PermanentIngestError(f"XLSX 工作表解析失败 ({file_name}): {exc}") from exc
        finally:
            wb.close()
        return segments
