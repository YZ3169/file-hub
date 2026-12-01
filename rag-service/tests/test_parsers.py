import io
from docx import Document
from openpyxl import Workbook
from pptx import Presentation

from app.parsers import parse_document


def _make_minimal_pdf(text: str) -> bytes:
    stream = f"BT /F1 12 Tf 72 720 Td ({text}) Tj ET".encode("latin-1")
    objs = [
        b"1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n",
        b"2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n",
        b"3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >> endobj\n",
        f"4 0 obj << /Length {len(stream)} >> stream\n".encode("latin-1") + stream + b"\nendstream endobj\n",
        b"5 0 obj << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> endobj\n",
    ]
    out = bytearray(b"%PDF-1.4\n")
    offsets = []
    for obj in objs:
        offsets.append(len(out))
        out.extend(obj)
    xref_pos = len(out)
    out.extend(f"xref\n0 {len(objs) + 1}\n0000000000 65535 f \n".encode("latin-1"))
    for off in offsets:
        out.extend(f"{off:010d} 00000 n \n".encode("latin-1"))
    out.extend(
        f"trailer << /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref_pos}\n%%EOF\n".encode("latin-1")
    )
    return bytes(out)


def test_markdown_parser_preserves_headings_and_ignores_code_fence_comments():
    md = (
        "# 总览\n"
        "介绍段落\n"
        "## 权限设计\n"
        "```python\n"
        "# 这是代码注释不是标题\n"
        "print('ok')\n"
        "```\n"
        "权限说明正文\n"
    ).encode("utf-8")
    segs = parse_document(md, "design.md")
    assert len(segs) == 2
    assert segs[0].heading_path == "总览"
    assert "介绍段落" in segs[0].text
    assert segs[1].heading_path == "总览 > 权限设计"
    assert "# 这是代码注释不是标题" in segs[1].text


def test_pdf_parser_extracts_page_number():
    pdf_bytes = _make_minimal_pdf("Hello FileHub RAG")
    segs = parse_document(pdf_bytes, "manual.pdf")
    assert len(segs) == 1
    assert segs[0].page_no == 1
    assert "Hello FileHub RAG" in segs[0].text


def test_docx_xlsx_pptx_parsers():
    doc = Document()
    doc.add_heading("第一章", level=1)
    doc.add_paragraph("审批流程说明")
    tbl = doc.add_table(rows=1, cols=2)
    tbl.cell(0, 0).text = "角色"
    tbl.cell(0, 1).text = "权限"
    buf = io.BytesIO()
    doc.save(buf)
    docx_segs = parse_document(buf.getvalue(), "spec.docx")
    assert any("审批流程说明" in s.text and "角色 | 权限" in s.text for s in docx_segs)

    wb = Workbook()
    ws = wb.active
    ws.title = "费用表"
    ws.append(["项目", "金额"])
    ws.append(["服务器", "1200"])
    xbuf = io.BytesIO()
    wb.save(xbuf)
    xlsx_segs = parse_document(xbuf.getvalue(), "cost.xlsx")
    assert len(xlsx_segs) == 1
    assert xlsx_segs[0].heading_path == "费用表"
    assert "服务器 | 1200" in xlsx_segs[0].text

    prs = Presentation()
    slide = prs.slides.add_slide(prs.slide_layouts[1])
    slide.shapes.title.text = "项目汇报"
    slide.placeholders[1].text = "支持离线知识库"
    pbuf = io.BytesIO()
    prs.save(pbuf)
    pptx_segs = parse_document(pbuf.getvalue(), "deck.pptx")
    assert len(pptx_segs) == 1
    assert pptx_segs[0].page_no == 1
    assert pptx_segs[0].heading_path == "项目汇报"
    assert "支持离线知识库" in pptx_segs[0].text
