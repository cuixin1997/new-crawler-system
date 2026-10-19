"""Optional package startup configuration, independent from app.py tasks."""

HOOK = None
# Enable the hook capability and replace the package/path to mirror one endpoint:
# HOOK = {
#     "package": "com.example.app",
#     "rules": [{"host": "api.example.com", "path": "/api/items", "maxBodyBytes": 2097152}],
# }


def initialize(ctx):
    ctx.log("示例脚本初始化完成：" + ctx.getBizCode())
