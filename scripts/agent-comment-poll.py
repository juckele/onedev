#!/usr/bin/env python3
"""Poll OneDev touch cursors and post review updates for an agent session.

Uses only the Python standard library so Codex, Antigravity, and Claude Code can
all invoke the same CLI directly. Routes polled events to a session by checking:
  - explicit --commit, --pr, --branch, or --issue selectors
  - Agent-Session git commit trailers on commented commits and PR updates
  - optional @handle mentions via --mention
By default skips comments/replies authored by the authenticated token user.

Write subcommands (reply, resolve, unresolve, pr-reply, pr-description) handle
OneDev's mixed JSON-object and raw-string REST request bodies so callers do not
need to hand-craft curl commands.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

TRAILER_RE = re.compile(r"^([A-Za-z][A-Za-z0-9-]*):\s*(.+?)\s*$")
DEFAULT_STATE_DIR = Path.home() / ".local" / "state" / "agent-comment-poll"


class OneDevError(RuntimeError):
    """Raised on HTTP errors other than 404."""


class OneDevClient:
    def __init__(self, base_url: str, token: str, timeout: float = 30.0) -> None:
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.timeout = timeout

    def _request(
        self,
        method: str,
        path: str,
        *,
        params: dict[str, Any] | None = None,
        data: bytes | None = None,
        content_type: str | None = None,
        allow_404: bool = False,
    ) -> Any:
        url = f"{self.base_url}/~api{path}"
        if params:
            query = urllib.parse.urlencode({k: v for k, v in params.items() if v is not None}, doseq=True)
            if query:
                url = f"{url}?{query}"
        headers = {
            "Authorization": f"Bearer {self.token}",
            "Accept": "application/json",
        }
        if content_type is not None:
            headers["Content-Type"] = content_type
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw.strip() else None
        except urllib.error.HTTPError as err:
            if allow_404 and err.code == 404:
                return None
            detail = err.read().decode("utf-8", errors="replace").strip()
            raise OneDevError(f"{method} {url} returned HTTP {err.code}: {detail}") from err

    def get(self, path: str, params: dict[str, Any] | None = None, allow_404: bool = False) -> Any:
        return self._request("GET", path, params=params, allow_404=allow_404)

    def post_json(self, path: str, payload: Any) -> Any:
        data = json.dumps(payload).encode("utf-8")
        return self._request("POST", path, data=data, content_type="application/json")

    def post_text(self, path: str, text: str | None = None) -> Any:
        # OneDev's JAX-RS String endpoints consume @Consumes(application/json)
        # via Jersey's StringMessageProvider, so send raw UTF-8 rather than a
        # JSON-quoted string (which would store literal surrounding quotes).
        data = text.encode("utf-8") if text is not None else None
        return self._request("POST", path, data=data, content_type="application/json")


def extract_agent_sessions(message: str) -> list[str]:
    """Read Agent-Session values from the trailing git trailer block."""
    if not message:
        return []
    lines = message.replace("\r\n", "\n").rstrip("\n").split("\n")
    block: list[str] = []
    for line in reversed(lines):
        if not line.strip():
            break
        block.append(line)
    block.reverse()
    if not block:
        return []
    sessions: list[str] = []
    for line in block:
        match = TRAILER_RE.match(line)
        if not match:
            return []
        if match.group(1).lower() == "agent-session":
            sessions.append(match.group(2))
    return sessions


def mention_matches(text: str | None, mentions: list[str]) -> bool:
    if not text or not mentions:
        return False
    for handle in mentions:
        pattern = r"(?<![A-Za-z0-9_.-])@" + re.escape(handle.lstrip("@")) + r"(?![A-Za-z0-9_.-])"
        if re.search(pattern, text, flags=re.IGNORECASE):
            return True
    return False


def hash_matches(commit_hash: str | None, prefixes: list[str]) -> bool:
    if not commit_hash or not prefixes:
        return False
    lower = commit_hash.lower()
    return any(lower.startswith(prefix.lower()) for prefix in prefixes)


def default_state_path(project_id: int, args: argparse.Namespace) -> Path:
    parts = [f"project-{project_id}"]
    if args.session:
        parts.append(f"session-{re.sub(r'[^A-Za-z0-9_.-]+', '_', args.session)}")
    elif args.pr:
        parts.append("pr-" + "-".join(str(p) for p in sorted(args.pr)))
    elif args.branch:
        parts.append("branch-" + re.sub(r"[^A-Za-z0-9_.-]+", "_", "-".join(sorted(args.branch))))
    else:
        parts.append("default")
    return DEFAULT_STATE_DIR / ("_".join(parts) + ".json")


def load_state(path: Path) -> dict[str, Any]:
    if not path.exists():
        return {
            "cursors": {"code": 0, "pr": 0, "issue": 0},
            "seen": [],
            "commentStatus": {},
            "commitSessions": {},
        }
    return json.loads(path.read_text(encoding="utf-8"))


def save_state(path: Path, state: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".agent-comment-poll-", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(state, fh, indent=2, sort_keys=True)
            fh.write("\n")
        os.replace(tmp_name, path)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def resolve_project_id(client: OneDevClient, project_arg: str) -> int:
    if project_arg.isdigit():
        return int(project_arg)
    projects = client.get("/projects", {"query": f'"Path" is "{project_arg}"', "offset": 0, "count": 2})
    if not projects:
        raise OneDevError(f"Project not found: {project_arg}")
    return int(projects[0]["id"])


class Poller:
    def __init__(self, client: OneDevClient, project_id: int, args: argparse.Namespace, state: dict[str, Any]) -> None:
        self.client = client
        self.project_id = project_id
        self.args = args
        self.state = state
        self.kinds = {k.strip().lower() for k in args.kinds.split(",") if k.strip()}
        self.seen: set[str] = set(state.get("seen", []))
        self.comment_status: dict[str, bool] = state.get("commentStatus", {})
        self.commit_sessions: dict[str, list[str]] = state.get("commitSessions", {})
        self.pr_cache: dict[int, dict[str, Any] | None] = {}
        self.pr_match_cache: dict[int, bool] = {}
        self.my_user_id: int | None = None
        if not args.include_self:
            me = client.get("/users/me")
            if me and "id" in me:
                self.my_user_id = int(me["id"])

    def _is_self(self, user_id: Any) -> bool:
        return self.my_user_id is not None and user_id is not None and int(user_id) == self.my_user_id

    def _commit_has_session(self, commit_hash: str | None) -> bool:
        if not commit_hash or not self.args.session:
            return False
        if commit_hash not in self.commit_sessions:
            commit = self.client.get(
                f"/repositories/{self.project_id}/commits/{commit_hash}",
                {"field": ["SUBJECT", "BODY"]},
                allow_404=True,
            )
            if not commit:
                self.commit_sessions[commit_hash] = []
            else:
                text = "\n".join(part for part in (commit.get("subject"), commit.get("body")) if part)
                self.commit_sessions[commit_hash] = extract_agent_sessions(text)
        return self.args.session in self.commit_sessions[commit_hash]

    def _get_pr(self, pr_id: int) -> dict[str, Any] | None:
        if pr_id not in self.pr_cache:
            self.pr_cache[pr_id] = self.client.get(f"/pulls/{pr_id}", allow_404=True)
        return self.pr_cache[pr_id]

    def _pr_matches(self, pr_id: int) -> bool:
        if self.args.all:
            return True
        if pr_id in self.pr_match_cache:
            return self.pr_match_cache[pr_id]
        matched = False
        if self.args.pr and pr_id in self.args.pr:
            matched = True
        else:
            pr = self._get_pr(pr_id)
            if pr:
                if self.args.branch and pr.get("sourceBranch") in self.args.branch:
                    matched = True
                elif self.args.session:
                    updates = self.client.get(f"/pulls/{pr_id}/updates", allow_404=True) or []
                    for update in updates:
                        head = update.get("headCommitHash")
                        if hash_matches(head, self.args.commit) or self._commit_has_session(head):
                            matched = True
                            break
                elif self.args.commit:
                    updates = self.client.get(f"/pulls/{pr_id}/updates", allow_404=True) or []
                    if any(hash_matches(update.get("headCommitHash"), self.args.commit) for update in updates):
                        matched = True
        self.pr_match_cache[pr_id] = matched
        return matched

    def _code_comment_owned(self, comment: dict[str, Any]) -> bool:
        if self.args.all:
            return True
        compare = comment.get("compareContext") or {}
        pr_id = compare.get("pullRequestId")
        if pr_id is not None and self._pr_matches(int(pr_id)):
            return True
        mark = comment.get("mark") or {}
        marked_commit = mark.get("commitHash")
        new_commit = compare.get("newCommitHash")
        if hash_matches(marked_commit, self.args.commit) or hash_matches(new_commit, self.args.commit):
            return True
        if self._commit_has_session(marked_commit):
            return True
        if new_commit and new_commit != marked_commit and self._commit_has_session(new_commit):
            return True
        return False

    def _drain_changes(self, endpoint: str, cursor_key: str) -> list[dict[str, Any]]:
        cursors = self.state.setdefault("cursors", {"code": 0, "pr": 0, "issue": 0})
        after = int(cursors.get(cursor_key, 0))
        items: list[dict[str, Any]] = []
        while True:
            page = self.client.get(endpoint, {"projectId": self.project_id, "after": after, "count": 100})
            batch = page.get("items") or []
            next_after = int(page.get("lastTouchId", after))
            items.extend(batch)
            if next_after <= after:
                break
            after = next_after
            # Issue filtering can return fewer than 100 items even when the scanned DB page was full.
            if cursor_key != "issue" and len(batch) < 100:
                break
        cursors[cursor_key] = after
        return items

    def _mark_seen(self, key: str, emit: bool) -> bool:
        if key in self.seen:
            return False
        self.seen.add(key)
        return emit

    def _poll_code_comments(self, emit: bool) -> list[dict[str, Any]]:
        events: list[dict[str, Any]] = []
        touched_ids: dict[int, int] = {}
        for item in self._drain_changes("/code-comments/changes", "code"):
            touched_ids[int(item["entityId"])] = int(item["touchId"])
        for comment_id, touch_id in touched_ids.items():
            comment = self.client.get(f"/code-comments/{comment_id}", allow_404=True)
            if not comment:
                continue
            owned = self._code_comment_owned(comment)
            mark = comment.get("mark") or {}
            compare = comment.get("compareContext") or {}
            pr_id = compare.get("pullRequestId")

            root_key = f"code-comment:{comment_id}"
            if root_key not in self.seen:
                self.seen.add(root_key)
                if emit and not self._is_self(comment.get("userId")):
                    if owned or mention_matches(comment.get("content"), self.args.mention):
                        events.append({
                            "kind": "code-comment",
                            "touchId": touch_id,
                            "projectId": self.project_id,
                            "commentId": comment_id,
                            "pullRequestId": pr_id,
                            "commitHash": mark.get("commitHash"),
                            "path": mark.get("path"),
                            "range": mark.get("range"),
                            "userId": comment.get("userId"),
                            "date": comment.get("createDate"),
                            "resolved": bool(comment.get("resolved")),
                            "content": comment.get("content"),
                        })

            replies = self.client.get(f"/code-comments/{comment_id}/replies", allow_404=True) or []
            for reply in replies:
                reply_id = int(reply["id"])
                reply_key = f"code-comment-reply:{reply_id}"
                if reply_key in self.seen:
                    continue
                self.seen.add(reply_key)
                if emit and not self._is_self(reply.get("userId")):
                    if owned or mention_matches(reply.get("content"), self.args.mention):
                        events.append({
                            "kind": "code-comment-reply",
                            "touchId": touch_id,
                            "projectId": self.project_id,
                            "commentId": comment_id,
                            "replyId": reply_id,
                            "pullRequestId": pr_id,
                            "commitHash": mark.get("commitHash"),
                            "path": mark.get("path"),
                            "range": mark.get("range"),
                            "userId": reply.get("userId"),
                            "date": reply.get("date"),
                            "resolved": bool(comment.get("resolved")),
                            "content": reply.get("content"),
                        })

            status_key = str(comment_id)
            resolved = bool(comment.get("resolved"))
            prev_status = self.comment_status.get(status_key)
            self.comment_status[status_key] = resolved
            last_activity = comment.get("lastActivity") or {}
            if (
                emit
                and prev_status is not None
                and prev_status != resolved
                and owned
                and not self._is_self(last_activity.get("userId"))
            ):
                events.append({
                    "kind": "code-comment-status",
                    "touchId": touch_id,
                    "projectId": self.project_id,
                    "commentId": comment_id,
                    "pullRequestId": pr_id,
                    "commitHash": mark.get("commitHash"),
                    "path": mark.get("path"),
                    "resolved": resolved,
                })
        return events

    def _poll_pulls(self, emit: bool) -> list[dict[str, Any]]:
        events: list[dict[str, Any]] = []
        touched_ids: dict[int, int] = {}
        for item in self._drain_changes("/pulls/changes", "pr"):
            touched_ids[int(item["entityId"])] = int(item["touchId"])
        for pr_id, touch_id in touched_ids.items():
            pr = self._get_pr(pr_id)
            if not pr:
                continue
            owned = self._pr_matches(pr_id)
            comments = self.client.get(f"/pulls/{pr_id}/comments", allow_404=True) or []
            for comment in comments:
                comment_id = int(comment["id"])
                key = f"pull-comment:{comment_id}"
                if key in self.seen:
                    continue
                self.seen.add(key)
                if emit and not self._is_self(comment.get("userId")):
                    if owned or mention_matches(comment.get("content"), self.args.mention):
                        events.append({
                            "kind": "pull-comment",
                            "touchId": touch_id,
                            "projectId": self.project_id,
                            "pullRequestId": pr_id,
                            "pullRequestNumber": pr.get("number"),
                            "sourceBranch": pr.get("sourceBranch"),
                            "commentId": comment_id,
                            "userId": comment.get("userId"),
                            "date": comment.get("date"),
                            "content": comment.get("content"),
                        })
        return events

    def _poll_issues(self, emit: bool) -> list[dict[str, Any]]:
        events: list[dict[str, Any]] = []
        touched_ids: dict[int, int] = {}
        for item in self._drain_changes("/issues/changes", "issue"):
            touched_ids[int(item["entityId"])] = int(item["touchId"])
        for issue_id, touch_id in touched_ids.items():
            owned = self.args.all or (self.args.issue and issue_id in self.args.issue)
            if not owned and not self.args.mention and emit:
                # Still mark existing comments seen only if needed; skip fetching when nothing can match.
                continue
            issue = self.client.get(f"/issues/{issue_id}", allow_404=True)
            if not issue:
                continue
            comments = self.client.get(f"/issues/{issue_id}/comments", allow_404=True) or []
            for comment in comments:
                comment_id = int(comment["id"])
                key = f"issue-comment:{comment_id}"
                if key in self.seen:
                    continue
                self.seen.add(key)
                if emit and not self._is_self(comment.get("userId")):
                    if owned or mention_matches(comment.get("content"), self.args.mention):
                        events.append({
                            "kind": "issue-comment",
                            "touchId": touch_id,
                            "projectId": self.project_id,
                            "issueId": issue_id,
                            "issueNumber": issue.get("number"),
                            "commentId": comment_id,
                            "userId": comment.get("userId"),
                            "date": comment.get("date"),
                            "content": comment.get("content"),
                        })
        return events

    def run_once(self, emit: bool = True) -> list[dict[str, Any]]:
        self.pr_cache.clear()
        self.pr_match_cache.clear()
        events: list[dict[str, Any]] = []
        if "code" in self.kinds:
            events.extend(self._poll_code_comments(emit))
        if "pr" in self.kinds:
            events.extend(self._poll_pulls(emit))
        if "issue" in self.kinds:
            events.extend(self._poll_issues(emit))
        self.state["seen"] = sorted(self.seen)
        self.state["commentStatus"] = self.comment_status
        self.state["commitSessions"] = self.commit_sessions
        return events


def load_token(args: argparse.Namespace) -> str:
    if args.token:
        return args.token.strip()
    if os.environ.get("ONEDEV_TOKEN"):
        return os.environ["ONEDEV_TOKEN"].strip()
    token_file = args.token_file or os.environ.get("ONEDEV_TOKEN_FILE")
    if token_file:
        return Path(token_file).expanduser().read_text(encoding="utf-8").strip()
    raise SystemExit("Provide --token, --token-file, ONEDEV_TOKEN, or ONEDEV_TOKEN_FILE")


def reply_code_comment(client: OneDevClient, comment_id: int, content: str) -> dict[str, Any]:
    reply_id = client.post_json("/code-comment-replies", {"commentId": comment_id, "content": content})
    return {"commentId": comment_id, "replyId": reply_id}


def set_code_comment_resolved(
    client: OneDevClient, comment_id: int, resolved: bool, note: str | None = None
) -> dict[str, Any]:
    action = "resolve" if resolved else "unresolve"
    client.post_text(f"/code-comments/{comment_id}/{action}", note)
    return {"commentId": comment_id, "resolved": resolved}


def reply_pull_request(client: OneDevClient, pr_id: int, content: str) -> dict[str, Any]:
    me = client.get("/users/me")
    if not me or "id" not in me:
        raise OneDevError("GET /users/me did not return an authenticated user id")
    comment_id = client.post_json(
        "/pull-request-comments",
        {"requestId": pr_id, "userId": int(me["id"]), "content": content},
    )
    return {"pullRequestId": pr_id, "commentId": comment_id}


def update_pull_request_description(client: OneDevClient, pr_id: int, description: str) -> dict[str, Any]:
    client.post_text(f"/pulls/{pr_id}/description", description)
    return {"pullRequestId": pr_id, "updated": True}


def read_body(args: argparse.Namespace, *, required: bool, allow_blank: bool = False) -> str | None:
    if args.body_file is not None:
        if args.body_file == "-":
            text = sys.stdin.read()
        else:
            text = Path(args.body_file).expanduser().read_text(encoding="utf-8")
    else:
        text = args.body
    if text is None:
        if required:
            raise SystemExit("Provide --body or --body-file")
        return None
    if not allow_blank and not text.strip():
        raise SystemExit("Body must not be blank")
    return text


def _add_body_args(parser: argparse.ArgumentParser, *, required: bool, help_label: str) -> None:
    group = parser.add_mutually_exclusive_group(required=required)
    group.add_argument("--body", default=None, help=f"{help_label} text")
    group.add_argument("--body-file", default=None, help=f"Read {help_label.lower()} from file, or '-' for stdin")


def build_parser() -> argparse.ArgumentParser:
    auth_parent = argparse.ArgumentParser(add_help=False)
    auth_parent.add_argument("--url", default=os.environ.get("ONEDEV_URL", "http://127.0.0.1:6610"))
    auth_parent.add_argument("--token", default=None)
    auth_parent.add_argument("--token-file", default=None)
    auth_parent.add_argument("--pretty", action="store_true", help="Pretty-print JSON output")

    poll_parent = argparse.ArgumentParser(add_help=False)
    poll_parent.add_argument("--project", default=os.environ.get("ONEDEV_PROJECT"), required=False)
    poll_parent.add_argument("--session", default=os.environ.get("ONEDEV_SESSION"), help="Match Agent-Session commit trailers")
    poll_parent.add_argument("--pr", type=int, action="append", default=[], help="Match pull request id (repeatable)")
    poll_parent.add_argument("--branch", action="append", default=[], help="Match pull request source branch (repeatable)")
    poll_parent.add_argument("--commit", action="append", default=[], help="Match commit hash or prefix (repeatable)")
    poll_parent.add_argument("--issue", type=int, action="append", default=[], help="Match issue id (repeatable)")
    poll_parent.add_argument("--mention", action="append", default=[], help="Also match @handle mentions (repeatable)")
    poll_parent.add_argument("--all", action="store_true", help="Emit comments from all items in the project")
    poll_parent.add_argument("--include-self", action="store_true", help="Do not filter out the token owner's own comments")
    poll_parent.add_argument("--kinds", default="code,pr,issue", help="Comma-separated subset of: code,pr,issue")
    poll_parent.add_argument("--state", type=Path, default=None, help="Path to cursor state JSON file")
    poll_parent.add_argument("--interval", type=float, default=2.0, help="Seconds between polls in wait mode")
    poll_parent.add_argument("--timeout", type=float, default=0.0, help="Max seconds to wait (0 = no timeout)")

    parser = argparse.ArgumentParser(description="Poll OneDev touch cursors and post review updates.")
    subparsers = parser.add_subparsers(dest="command", required=True)

    subparsers.add_parser("init", parents=[auth_parent, poll_parent], help="Initialize cursors without emitting events")
    subparsers.add_parser("poll", parents=[auth_parent, poll_parent], help="Poll once for new matching events")
    subparsers.add_parser("wait", parents=[auth_parent, poll_parent], help="Poll repeatedly until a matching event arrives")

    reply_parser = subparsers.add_parser("reply", parents=[auth_parent], help="Reply to a code comment")
    reply_parser.add_argument("comment_id", type=int, help="Code comment id")
    _add_body_args(reply_parser, required=True, help_label="Reply")

    resolve_parser = subparsers.add_parser("resolve", parents=[auth_parent], help="Resolve a code comment")
    resolve_parser.add_argument("comment_id", type=int, help="Code comment id")
    _add_body_args(resolve_parser, required=False, help_label="Note")

    unresolve_parser = subparsers.add_parser("unresolve", parents=[auth_parent], help="Unresolve a code comment")
    unresolve_parser.add_argument("comment_id", type=int, help="Code comment id")
    _add_body_args(unresolve_parser, required=False, help_label="Note")

    pr_reply_parser = subparsers.add_parser("pr-reply", parents=[auth_parent], help="Post a pull request comment")
    pr_reply_parser.add_argument("pr_id", type=int, help="Pull request id")
    _add_body_args(pr_reply_parser, required=True, help_label="Comment")

    pr_desc_parser = subparsers.add_parser(
        "pr-description", parents=[auth_parent], help="Update a pull request description"
    )
    pr_desc_parser.add_argument("pr_id", type=int, help="Pull request id")
    _add_body_args(pr_desc_parser, required=True, help_label="Description")

    return parser


def emit_json(payload: Any, pretty: bool) -> None:
    if pretty:
        print(json.dumps(payload, indent=2))
    else:
        print(json.dumps(payload))


def emit_events(events: list[dict[str, Any]], pretty: bool) -> None:
    if pretty:
        print(json.dumps(events, indent=2))
    else:
        for event in events:
            print(json.dumps(event))


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    token = load_token(args)
    client = OneDevClient(args.url, token)

    if args.command == "reply":
        body = read_body(args, required=True, allow_blank=False)
        emit_json(reply_code_comment(client, args.comment_id, body), args.pretty)
        return 0
    if args.command == "resolve":
        note = read_body(args, required=False, allow_blank=False)
        emit_json(set_code_comment_resolved(client, args.comment_id, True, note), args.pretty)
        return 0
    if args.command == "unresolve":
        note = read_body(args, required=False, allow_blank=False)
        emit_json(set_code_comment_resolved(client, args.comment_id, False, note), args.pretty)
        return 0
    if args.command == "pr-reply":
        body = read_body(args, required=True, allow_blank=False)
        emit_json(reply_pull_request(client, args.pr_id, body), args.pretty)
        return 0
    if args.command == "pr-description":
        body = read_body(args, required=True, allow_blank=True)
        emit_json(update_pull_request_description(client, args.pr_id, body), args.pretty)
        return 0

    if not args.project:
        parser.error("--project (or ONEDEV_PROJECT) is required")
    if args.command != "init" and not (
        args.all or args.session or args.pr or args.branch or args.commit or args.issue or args.mention
    ):
        parser.error("Specify at least one selector (--session, --pr, --branch, --commit, --issue, --mention) or --all")

    project_id = resolve_project_id(client, args.project)
    state_path = (args.state or default_state_path(project_id, args)).expanduser()
    state = load_state(state_path)
    poller = Poller(client, project_id, args, state)

    if args.command == "init":
        poller.run_once(emit=False)
        save_state(state_path, state)
        print(json.dumps({"state": str(state_path), "cursors": state["cursors"]}))
        return 0

    if args.command == "poll":
        events = poller.run_once(emit=True)
        save_state(state_path, state)
        emit_events(events, args.pretty)
        return 0

    deadline = (time.monotonic() + args.timeout) if args.timeout > 0 else None
    while True:
        events = poller.run_once(emit=True)
        save_state(state_path, state)
        if events:
            emit_events(events, args.pretty)
            return 0
        if deadline is not None and time.monotonic() >= deadline:
            return 2
        time.sleep(args.interval)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except KeyboardInterrupt:
        raise SystemExit(130)
