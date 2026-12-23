import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { ApiError, api, authRefresh, authToken, clearAuthSession, isApiConflict } from "@/lib/api";

/** 构造一个只包含 request() 用到的字段的响应对象 */
function jsonResponse(status: number, body: unknown): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body
  } as Response;
}

describe("api request 统一解包", () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    clearAuthSession();
  });

  it("成功响应返回 Result.data", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse(200, { code: 200, message: "success", data: { id: "board-1", title: "画布" } })
    );
    vi.stubGlobal("fetch", fetchMock);

    await expect(api.getBoard("board-1")).resolves.toEqual({ id: "board-1", title: "画布" });
  });

  it("列表响应返回 Result.data 数组", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(
      jsonResponse(200, { code: 200, message: "success", data: [{ id: "s1" }] })
    ));

    await expect(api.listShapes("board-1")).resolves.toEqual([{ id: "s1" }]);
  });

  it("204 响应返回 undefined，不尝试解析空 body", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(jsonResponse(204, null)));

    await expect(api.deleteBoard("board-1")).resolves.toBeUndefined();
  });

  it("失败响应优先读取 message，而不是旧字段 error", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(
      jsonResponse(404, { code: 404, message: "画布不存在", data: null })
    ));

    await expect(api.getBoard("missing")).rejects.toThrow("画布不存在");
  });

  it("401 时用刷新令牌续期并重试一次，刷新响应同样解包 data", async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(jsonResponse(401, { code: 401, message: "未登录", data: null }))
      .mockResolvedValueOnce(jsonResponse(200, {
        code: 200,
        message: "success",
        data: {
          token: "new-access",
          refreshToken: "new-refresh",
          user: { email: "alice@test.com", displayName: "Alice" }
        }
      }))
      .mockResolvedValueOnce(jsonResponse(200, {
        code: 200,
        message: "success",
        data: { id: "board-1", title: "画布" }
      }));
    vi.stubGlobal("fetch", fetchMock);
    authRefresh.set("old-refresh");

    await expect(api.getBoard("board-1")).resolves.toEqual({ id: "board-1", title: "画布" });

    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(authToken.get()).toBe("new-access");
    expect(authRefresh.get()).toBe("new-refresh");
  });

  it("上传文件成功时返回 Result.data", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(
      jsonResponse(200, { code: 200, message: "success", data: { id: "file-1", filename: "a.txt" } })
    ));

    const file = new File(["abc"], "a.txt", { type: "text/plain" });
    await expect(api.uploadFile("board-1", file)).resolves.toEqual({ id: "file-1", filename: "a.txt" });
  });

  it("上传失败时读取 message", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(
      jsonResponse(413, { code: 413, message: "上传文件过大", data: null })
    ));

    const file = new File(["abc"], "a.txt", { type: "text/plain" });
    await expect(api.uploadFile("board-1", file)).rejects.toThrow("上传文件过大");
  });

  it("409 冲突抛出带状态码的 ApiError，可被 isApiConflict 识别", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(
      jsonResponse(409, { code: 409, message: "画布内容已被更新，请刷新后重试", data: null })
    ));

    try {
      await api.saveBoardCanvas("board-1", { expectedRevision: 1, elements: [], bindings: [] });
      expect.unreachable("应当抛出冲突错误");
    } catch (error) {
      expect(error).toBeInstanceOf(ApiError);
      expect((error as ApiError).status).toBe(409);
      expect(isApiConflict(error)).toBe(true);
      expect((error as Error).message).toBe("画布内容已被更新，请刷新后重试");
    }
  });

  it("保存画布携带 expectedRevision 与元素版本号，并返回元素版本映射", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse(200, {
        code: 200,
        message: "success",
        data: { revision: 9, elementVersions: [{ elementId: "shape:a", version: 2 }] }
      })
    );
    vi.stubGlobal("fetch", fetchMock);

    await expect(api.saveBoardCanvas("board-1", {
      expectedRevision: 8,
      elements: [{
        elementId: "shape:a",
        elementType: "geo",
        recordJson: "{}",
        version: 1
      }],
      bindings: []
    })).resolves.toEqual({ revision: 9, elementVersions: [{ elementId: "shape:a", version: 2 }] });

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toContain("/api/boards/board-1/canvas");
    const body = JSON.parse(String(init.body));
    expect(body.expectedRevision).toBe(8);
    expect(body.elements[0].version).toBe(1);
  });

  it("结构编辑接口在请求体或 query 携带 expectedRevision", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse(200, { code: 200, message: "success", data: { revision: 3, changedShapes: [], changedEdges: [] } })
    );
    vi.stubGlobal("fetch", fetchMock);

    await api.createShape("board-1", { parentId: null, title: "根", expectedRevision: 2 });
    await api.deleteShape("shape-1", 2);
    await api.applyBoardLayout("board-1", 2);
    await api.setCollapsed("board-1", "shape-1", true, 2);

    const calls = fetchMock.mock.calls as [string, RequestInit][];
    expect(JSON.parse(String(calls[0][1].body)).expectedRevision).toBe(2);
    expect(calls[1][0]).toContain("/api/shapes/shape-1?expectedRevision=2");
    expect(calls[2][0]).toContain("/api/boards/board-1/layout/apply?expectedRevision=2");
    expect(JSON.parse(String(calls[3][1].body)).expectedRevision).toBe(2);
  });

  it("登出接口调用 /api/auth/logout", async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse(204, null));
    vi.stubGlobal("fetch", fetchMock);

    await expect(api.logout()).resolves.toBeUndefined();
    expect(fetchMock.mock.calls[0][0]).toContain("/api/auth/logout");
  });
});
