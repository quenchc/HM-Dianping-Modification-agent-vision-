"""环境变量与模型配置。

约定：
- 密钥只从环境变量 / 本地 .env 读取，日志中不打印；
- 同一个变量名同时供 Java 与 Python 使用（见 config/hmdp.env.example）；
- 默认值保证“没有密钥也能启动”，真正的 Key 校验在 M4-02 实现。
"""

from functools import lru_cache

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
        case_sensitive=False,
    )

    app_name: str = "hmdp-agent"
    env: str = "local"
    host: str = "127.0.0.1"
    port: int = 8090
    log_level: str = "INFO"

    # Java 内部工具 API
    java_base_url: str = "http://127.0.0.1:8081"
    agent_internal_token: str = ""

    # 向量库
    qdrant_url: str = "http://127.0.0.1:6333"
    qdrant_collection: str = "hmdp_knowledge_current"

    # 模型
    deepseek_api_key: str = ""
    deepseek_base_url: str = "https://api.deepseek.com"
    deepseek_model: str = "deepseek-chat"
    dashscope_api_key: str = ""
    embedding_model: str = "text-embedding-v3"
    rerank_model: str = "gte-rerank"

    # 运行形态
    llm_mode: str = "real"  # real | mock
    # M0-05 决策：先 MemorySaver；需要跨重启恢复时再切 redis（6380 Redis Stack）
    checkpoint_backend: str = "memory"  # memory | redis
    checkpoint_redis_url: str = "redis://127.0.0.1:6380/0"


@lru_cache
def get_settings() -> Settings:
    return Settings()
