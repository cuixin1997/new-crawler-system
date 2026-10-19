"""Restore the Xiaohongshu mirror rules before any task is claimed."""

HOOK = {
    "package": "com.xingin.xhs",
    "rules": [
        {"host": "", "path": "/api/sns/v10/search/notes", "maxBodyBytes": 2097152},
        {"host": "", "path": "/api/sns/v1/note/imagefeed", "maxBodyBytes": 2097152},
        {"host": "", "path": "/api/sns/v1/note/detailfeed", "maxBodyBytes": 2097152},
        {"host": "", "path": "/api/sns/v5/note/comment/list", "maxBodyBytes": 2097152},
        {"host": "", "path": "/api/sns/v3/user/info", "maxBodyBytes": 2097152},
        {"host": "", "path": "/api/sns/v4/note/user/posted", "maxBodyBytes": 2097152},
    ],
}


def initialize(ctx):
    ctx.log("小红书监听规则已加载：" + ctx.getBizCode())
