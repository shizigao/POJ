const KEY = "poj:login:v1";

export interface SavedLogin {
  token: string;
  expiresAt: number; // 毫秒时间戳，不是剩余秒数
}

export function clearLogin(): boolean {
  try {
    sessionStorage.removeItem(KEY);
    return true;
  } catch {
    return false;
  }
}

export function saveLogin(value: SavedLogin): boolean {
  try {
    sessionStorage.setItem(KEY, JSON.stringify(value));
    return true;
  } catch {
    // 禁止存储或空间不足时，本次仍可使用内存中的登录态。
    return false;
  }
}

export function readLogin(): SavedLogin | null {
  try {
    const raw = sessionStorage.getItem(KEY);
    if (raw === null) return null;
    const data: unknown = JSON.parse(raw);
    if (
      data &&
      typeof data === "object" &&
      "token" in data &&
      typeof data.token === "string" &&
      /^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(data.token) &&
      "expiresAt" in data &&
      typeof data.expiresAt === "number" &&
      Number.isSafeInteger(data.expiresAt) &&
      data.expiresAt > Date.now()
    ) {
      return { token: data.token, expiresAt: data.expiresAt };
    }
  } catch {
    // JSON 损坏或浏览器禁用了存储。下方统一尝试移除无效记录。
  }
  clearLogin();
  return null;
}
