class PermanentIngestError(ValueError):
    """永久性入库/解析失败（文件损坏、格式不支持、体积超限、ZIP 炸弹等），重试无意义。"""


class IngestQueueFullError(RuntimeError):
    """事件入库队列已满，触发 503 反压。"""
