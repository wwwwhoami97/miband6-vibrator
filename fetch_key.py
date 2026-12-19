"""从小米云端获取手环 auth key。

小米账号在新设备/IP 登录时会触发二次验证（notificationUrl）。
本工具用 Edge 浏览器打开验证页面，由用户完成验证（短信验证码/手机确认），
随后捕获登录凭证（serviceToken / cUserId / ssecurity），调用 Mi Fitness 接口取出 auth key 并写入 config.json。

CLI 用法：python fetch_key.py [--email 账号] [--password 密码] [--region cn]
GUI 集成：gui.py 的“登录 / 获取密钥”对话框调用 login_and_fetch_key()。
"""

import argparse
import asyncio
import getpass
import hashlib
import json
import sys
import time
from pathlib import Path

import requests
from huami_token.constants import XIAOMI_HEADERS, XIAOMI_URLS
from huami_token.xiaomi import XiaomiClient, XiaomiSession, _parse_xiaomi_json
from playwright.async_api import async_playwright

SID = "miothealth"
CONFIG_PATH = Path(__file__).with_name("config.json")


class FetchKeyError(Exception):
    pass


def begin_login(email: str, password: str):
    """huami-token 登录前两步，返回 session 与 serviceLoginAuth2 响应。"""
    s = XiaomiSession(username=email, password=password)
    sign, qs, callback = s._get_login_page_params()
    payload = {
        "qs": qs,
        "callback": callback,
        "_json": "true",
        "_sign": sign,
        "user": email,
        "hash": hashlib.md5(password.encode()).hexdigest().upper(),
        "sid": SID,
        "_locale": "en_US",
    }
    r = requests.post(
        XIAOMI_URLS.SERVICE_LOGIN_AUTH2.value,
        data=payload,
        headers=XIAOMI_HEADERS.SERVICE_LOGIN_AUTH2.value,
        cookies={"deviceId": s.device_id},
        timeout=20,
    )
    return s, _parse_xiaomi_json(r.text)


async def complete_2fa(session: XiaomiSession, notification_url: str, progress=print):
    """打开浏览器完成二次验证，返回 (ssecurity, serviceToken, cUserId)。"""
    async with async_playwright() as p:
        browser = await p.chromium.launch(channel="msedge", headless=False)
        ctx = await browser.new_context()
        await ctx.add_cookies(
            [{"name": "deviceId", "value": session.device_id, "domain": ".xiaomi.com", "path": "/"}]
        )
        captured = {}

        def on_response(resp):
            hdr = resp.headers.get("extension-pragma")
            if hdr and "ssecurity" in hdr:
                try:
                    captured["ssecurity"] = json.loads(hdr).get("ssecurity")
                except Exception:
                    pass

        page = await ctx.new_page()
        page.on("response", on_response)
        await page.goto(notification_url)
        progress("已打开 Edge 验证窗口，请按页面提示完成验证（短信验证码/手机确认）...")

        deadline = time.time() + 300
        found = None
        while time.time() < deadline:
            names = {c["name"]: c["value"] for c in await ctx.cookies()}
            if names.get("serviceToken") and names.get("cUserId") and captured.get("ssecurity"):
                found = names
                break
            if not browser.is_connected():
                break
            await asyncio.sleep(1.0)
        await browser.close()
        if not found:
            raise FetchKeyError("未捕获到登录凭证（超时或验证窗口被关闭）")
        return captured["ssecurity"], found["serviceToken"], found["cUserId"]


def fetch_devices(session: XiaomiSession, region: str):
    client = XiaomiClient(session, region=region)
    return client.get_source_list()


def select_key(sources, want_mac="", progress=print):
    """从设备列表中选出 auth key，优先匹配 config.json 中的手环 MAC。"""
    chosen = None
    chosen_info = ("", "")
    for src in sources:
        name = (src.get("name") or "Unknown").strip()
        detail = src.get("detail", {})
        if isinstance(detail, str):
            detail = json.loads(detail)
        mac = (detail.get("mac") or src.get("mac") or "").upper()
        key = detail.get("auth_key", "")
        progress(f"设备: {name}  MAC={mac}  Key={'有' if key else '无'}")
        if key and want_mac and mac == want_mac:
            chosen = key
            chosen_info = (name, mac)
        elif key and chosen is None and "band" in name.lower():
            chosen = key
            chosen_info = (name, mac)
    if not chosen:
        raise FetchKeyError("未在设备列表中找到匹配的 auth key")
    return chosen, chosen_info[0], chosen_info[1]


def login_and_fetch_key(email, password, region="cn", want_mac="", progress=print):
    """登录小米账号并读取手环 auth key，返回 (key, 设备名, MAC)。"""
    progress("正在登录小米账号...")
    try:
        session, data = begin_login(email, password)
    except Exception as e:
        raise FetchKeyError(f"请求小米登录接口失败: {e}") from e

    if data.get("code") not in (0, "0"):
        raise FetchKeyError(f"登录失败: {data.get('description') or data.get('code')}")

    if data.get("ssecurity") and data.get("location"):
        session._ssecurity = data["ssecurity"]
        session._nonce = data.get("nonce")
        session._user_id = str(data.get("userId", ""))
        session._c_user_id = data.get("cUserId")
        session._location = data["location"]
        session._get_service_token()
        progress("登录成功（无需二次验证）")
    elif data.get("notificationUrl"):
        progress("小米账号要求二次验证")
        ssec, token, cuser = asyncio.run(complete_2fa(session, data["notificationUrl"], progress))
        session._ssecurity = ssec
        session._service_token = token
        session._c_user_id = cuser
        progress("二次验证完成，凭证已捕获")
    else:
        raise FetchKeyError(f"未知登录响应: {list(data.keys())}")

    progress("正在读取已绑定设备列表...")
    try:
        result = fetch_devices(session, region)
    except Exception as e:
        raise FetchKeyError(f"读取设备列表失败: {e}") from e
    sources = result.get("result", {}).get("list") or []
    if not sources:
        raise FetchKeyError("未找到已绑定设备")
    return select_key(sources, want_mac, progress)


def save_auth_key(key, account=None, region=None):
    """把 auth key 写入 config.json；account/region 仅用于下次预填，不保存密码。"""
    cfg = json.loads(CONFIG_PATH.read_text(encoding="utf-8")) if CONFIG_PATH.exists() else {}
    cfg["auth_key"] = key
    if account:
        cfg["account"] = account
    if region:
        cfg["region"] = region
    CONFIG_PATH.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--email")
    ap.add_argument("--password")
    ap.add_argument("--region", default="cn")
    args = ap.parse_args()
    email = args.email or input("小米账号（手机号/邮箱）: ").strip()
    password = args.password or getpass.getpass("密码: ")

    cfg = json.loads(CONFIG_PATH.read_text(encoding="utf-8")) if CONFIG_PATH.exists() else {}
    want_mac = (cfg.get("address") or "").upper()
    try:
        key, name, mac = login_and_fetch_key(email, password, args.region, want_mac, print)
    except FetchKeyError as e:
        print(f"错误: {e}", file=sys.stderr)
        return 1

    save_auth_key(key, account=email, region=args.region)
    print(f"已获取 {name}（{mac}）的 auth key，写入 {CONFIG_PATH.name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
