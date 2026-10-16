"""仅提取笔记、评论、用户的公开字段；未知版本的响应返回未识别。"""


SEARCH = "api/sns/v10/search/notes"
IMAGEFEED = "api/sns/v1/note/imagefeed"
DETAIL = "api/sns/v1/note/detailfeed"
POSTED = "api/sns/v4/note/user/posted"
USER = "api/sns/v3/user/info"
COMMENTS = "api/sns/v5/note/comment/list"
ENDPOINTS = (SEARCH, IMAGEFEED, DETAIL, POSTED, USER, COMMENTS)
ALIASES = {
    SEARCH: "search",
    IMAGEFEED: "imagefeed",
    DETAIL: "detailfeed",
    POSTED: "posted",
    USER: "user_info",
    COMMENTS: "comments",
}


def _text(value, limit=12000):
    if value is None or isinstance(value, (dict, list)):
        return ""
    return str(value).strip()[:limit]


def _get(obj, *keys):
    if not isinstance(obj, dict):
        return None
    for key in keys:
        value = obj.get(key)
        if value is not None and value != "":
            return value
    return None


def _user(obj):
    if not isinstance(obj, dict):
        return {}
    user_id = _text(_get(obj, "user_id", "userId", "userid", "uid", "id"), 128)
    nickname = _text(_get(obj, "nickname", "nick_name", "name"), 256)
    result = {}
    if user_id:
        result["id"] = user_id
    if nickname:
        result["nickname"] = nickname
    return result


def _note(item):
    if not isinstance(item, dict):
        return None
    card = _get(item, "note_card", "noteCard", "note")
    if not isinstance(card, dict):
        card = item
    note_id = _text(_get(card, "note_id", "noteId", "id")
                    or _get(item, "note_id", "noteId", "id"), 128)
    if not note_id:
        return None
    author = _user(_get(card, "user", "user_info", "userInfo") or _get(item, "user"))
    stats = _get(card, "interact_info", "interactInfo") or {}
    images = _get(card, "images_list", "image_list", "imageList", "images")

    def count(*keys):
        value = _get(stats, *keys)
        return _text(value if value is not None else _get(card, *keys), 64)

    result = {
        "kind": "note",
        "id": note_id,
        "title": _text(_get(card, "title", "display_title", "displayTitle"), 2000),
        "description": _text(_get(card, "desc", "description", "content")),
        "note_type": _text(_get(card, "type", "note_type", "noteType"), 64),
        "author": author,
        "like_count": count("nice_count", "liked_count", "like_count", "likedCount"),
        "collect_count": count("collected_count", "collect_count", "collectedCount"),
        "comment_count": count("comments_count", "comment_count", "commentCount"),
        "share_count": count("shared_count", "share_count", "shareCount"),
        "view_count": count("view_count", "viewCount"),
        "created_at": _text(_get(card, "timestamp", "create_time", "createTime", "time"), 64),
        "updated_at": _text(_get(card, "update_time", "updateTime"), 64),
    }
    if isinstance(images, list):
        result["image_count"] = len(images)
    return result


def _comment(item, parent_id="", fallback_note_id=""):
    if not isinstance(item, dict):
        return None
    comment_id = _text(_get(item, "id", "comment_id", "commentId"), 128)
    if not comment_id:
        return None
    result = {
        "kind": "comment",
        "id": comment_id,
        "note_id": _text(_get(item, "note_id", "noteId") or fallback_note_id, 128),
        "content": _text(_get(item, "content", "text")),
        "author": _user(_get(item, "user_info", "userInfo", "user")),
        "like_count": _text(_get(item, "like_count", "likeCount"), 64),
        "created_at": _text(_get(item, "create_time", "createTime", "time"), 64),
        "reply_count": _text(_get(item, "sub_comment_count", "subCommentCount"), 64),
    }
    if parent_id:
        result["parent_id"] = parent_id
    return result


def _list_at(data, *keys):
    if isinstance(data, list):
        return data, True
    if not isinstance(data, dict):
        return [], False
    for key in keys:
        if key in data and isinstance(data[key], list):
            return data[key], True
    return [], False


def parse_response(endpoint, payload, fallback_note_id=""):
    """返回 (公开字段记录列表, 是否识别该接口的响应结构)。"""
    if not isinstance(payload, dict):
        return [], False
    data = payload.get("data")
    if data is None:
        data = payload

    if endpoint == USER:
        if isinstance(data, dict):
            nested = _get(data, "user", "user_info", "userInfo")
            if isinstance(nested, dict):
                data = nested
        if not isinstance(data, dict):
            return [], False
        user = _user(data)
        if not user:
            return [], False
        liked = _get(data, "liked_count", "liked")
        result = {
            "kind": "user",
            **user,
            "description": _text(_get(data, "desc", "description", "bio")),
            "follower_count": _text(_get(data, "fans", "fans_count", "follower_count"), 64),
            "following_count": _text(_get(data, "follows", "follow_count", "following_count"), 64),
            "liked_count": "" if isinstance(liked, bool) else _text(liked, 64),
        }
        return [result], True

    if endpoint == COMMENTS:
        items, known = _list_at(data, "comments", "comment_list", "commentList", "list")
        records = []
        for item in items:
            comment = _comment(item, fallback_note_id=fallback_note_id)
            if comment:
                records.append(comment)
                children = _get(item, "sub_comments", "subComments")
                if isinstance(children, list):
                    for child in children:
                        sub = _comment(child, comment["id"], comment["note_id"])
                        if sub:
                            records.append(sub)
        return records, known

    if endpoint == IMAGEFEED:
        groups = data if isinstance(data, list) else [data]
        records = []
        known = False
        for group in groups:
            if not isinstance(group, dict):
                continue
            notes, has_notes = _list_at(group, "note_list", "noteList", "items", "notes")
            comments, has_comments = _list_at(group, "comment_list", "commentList")
            known = known or has_notes or has_comments
            for item in notes:
                note = _note(item)
                if note:
                    records.append(note)
            for item in comments:
                comment = _comment(item, fallback_note_id=fallback_note_id)
                if comment:
                    records.append(comment)
        return records, known

    if endpoint in (SEARCH, DETAIL, POSTED):
        items, known = _list_at(data, "items", "notes", "feeds", "list")
        if not known and isinstance(data, dict) and isinstance(data.get("note"), dict):
            items, known = [data["note"]], True
        return [note for item in items if (note := _note(item))], known

    return [], False
