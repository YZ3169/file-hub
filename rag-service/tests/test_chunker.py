from app.chunker import split_segments
from app.parsers.base import ParsedSegment


def test_chunker_preserves_metadata_and_splits_long_text():
    long_para = "这是一段用于测试分段切分的中文内容。" * 40
    segs = [
        ParsedSegment(text=long_para, page_no=3, heading_path="架构 > 存储"),
        ParsedSegment(text="第二部分短段落", page_no=4, heading_path="架构 > 检索"),
    ]
    chunks = split_segments(segs, chunk_size=180, chunk_overlap=30)
    assert len(chunks) >= 3
    assert chunks[0].chunk_index == 0
    assert chunks[0].page_no == 3
    assert chunks[0].heading_path == "架构 > 存储"
    assert chunks[-1].page_no == 4
    assert chunks[-1].heading_path == "架构 > 检索"
    assert all(len(c.content) <= 185 for c in chunks)
