"""bot_runner 和本地 CLI 桥共用的配置解析。"""


def config_bool(value, default=False):
    """兼容 JSON 布尔、0/1 和旧版字符串开关，缺值由调用方指定默认值。"""
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)) and value in (0, 1):
        return bool(value)
    if isinstance(value, str):
        value = value.strip().lower()
        if value in ("1", "true", "yes", "on"):
            return True
        if value in ("", "0", "false", "no", "off"):
            return False
    return default
