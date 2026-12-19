import pytest
from types import SimpleNamespace

import comments


class _RateLimitedClient:
    def get(self, url, params=None):
        return type("Response", (), {"status_code": 412})()

    def close(self):
        pass


def test_maximized_collection_does_not_return_partial_data_after_rate_limit(monkeypatch):
    monkeypatch.setattr(comments, "_build_session", lambda: _RateLimitedClient())
    monkeypatch.setattr(comments, "_try_sign_params", lambda params: params)
    monkeypatch.setattr(comments.time, "sleep", lambda *_: None)

    with pytest.raises(comments.CommentsIncomplete):
        comments.fetch_comments_maximized(1, max_pages_per_mode=2)


class _OnePageThenRateLimitClient:
    def __init__(self):
        self.calls = 0

    def get(self, url, params=None):
        self.calls += 1
        if self.calls == 1:
            replies = [{
                "rpid": i, "oid": 1, "mid": i,
                "member": {"uname": "viewer"},
                "content": {"message": "好看"}, "ctime": 0, "like": 0,
                "rcount": 0, "replies": [],
            } for i in range(20)]
            payload = {"code": 0, "data": {
                "replies": replies,
                "cursor": {"next": 2, "is_end": False, "is_begin": True, "all_count": 100},
            }}
            return SimpleNamespace(status_code=200, json=lambda: payload)
        return SimpleNamespace(status_code=412)

    def close(self):
        pass


def test_maximized_collection_raises_with_partial_page_count(monkeypatch):
    client = _OnePageThenRateLimitClient()
    monkeypatch.setattr(comments, "_build_session", lambda: client)
    monkeypatch.setattr(comments, "_try_sign_params", lambda params: params)
    monkeypatch.setattr(comments.time, "sleep", lambda *_: None)

    with pytest.raises(comments.CommentsIncomplete, match="已采 20 条"):
        comments.fetch_comments_maximized(1, max_pages_per_mode=2)
