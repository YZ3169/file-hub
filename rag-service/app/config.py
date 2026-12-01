from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", env_file_encoding="utf-8", extra="ignore")

    host: str = "127.0.0.1"
    port: int = 8090

    filehub_base_url: str = "http://127.0.0.1:18080"
    rag_internal_secret: str = ""

    qdrant_mode: str = "local"  # local | server
    qdrant_url: str = "http://127.0.0.1:6333"
    qdrant_api_key: str = ""
    sqlite_path: str = "./data/rag.db"

    embedding_base_url: str = ""
    embedding_api_key: str = ""
    embedding_model: str = ""

    chat_base_url: str = ""
    chat_api_key: str = ""
    chat_model: str = ""

    rerank_base_url: str = ""
    rerank_api_key: str = ""
    rerank_model: str = ""

    min_vector_score: float = 0.25
    min_rerank_score: float = 0.15
    chat_temperature: float = 0.0

    external_parser_url: str = ""

    chunk_size: int = 600
    chunk_overlap: int = 100
    parser_version: str = "v2"
    max_index_file_bytes: int = 50 * 1024 * 1024
    max_event_retries: int = 5
    sync_poll_interval_seconds: int = 15
    backfill_interval_seconds: int = 30
    disable_background_tasks: bool = False


def get_settings() -> Settings:
    return Settings()
