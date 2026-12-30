import { test, expect, type Page } from "@playwright/test";

const PUBLIC_URL = process.env.E2E_PUBLIC_URL ?? "http://127.0.0.1:18080";
const ADMIN_URL = process.env.E2E_ADMIN_URL ?? "http://127.0.0.1:18081";
const ADMIN_USER = "e2e-admin";
const ADMIN_PASS = "e2e-admin-passphrase-123";

function trackPageHealth(page: Page, allowHttpStatuses: number[] = []) {
  const consoleErrors: string[] = [];
  const pageErrors: string[] = [];
  const unexpectedStatuses: string[] = [];

  page.on("console", msg => {
    if (msg.type() !== "error") return;
    const text = msg.text();
    const expectedResourceError = allowHttpStatuses.some(code =>
      text.includes(`Failed to load resource: the server responded with a status of ${code}`),
    );
    if (!expectedResourceError) consoleErrors.push(text);
  });
  page.on("pageerror", err => {
    pageErrors.push(err.message);
  });
  page.on("response", resp => {
    const status = resp.status();
    if (status >= 400 && !allowHttpStatuses.includes(status)) {
      unexpectedStatuses.push(`${status} ${resp.request().method()} ${resp.url()}`);
    }
  });

  return {
    assertClean() {
      expect(consoleErrors, "Unexpected browser console errors").toEqual([]);
      expect(pageErrors, "Unexpected uncaught page errors").toEqual([]);
      expect(unexpectedStatuses, "Unexpected 4xx/5xx HTTP responses").toEqual([]);
    },
  };
}

test.describe.serial("Discord-Bot E2E regression suite", () => {
  test("enforces public vs private admin listener isolation", async ({ request }) => {
    expect((await request.get(`${PUBLIC_URL}/actuator/health/readiness`)).status()).toBe(200);
    expect((await request.get(`${ADMIN_URL}/actuator/health/readiness`)).status()).toBe(404);
    expect((await request.get(`${ADMIN_URL}/admin/api/session`)).status()).toBe(200);
    expect((await request.get(`${PUBLIC_URL}/admin/api/session`)).status()).toBe(404);
    expect((await request.get(`${PUBLIC_URL}/admin/`)).status()).toBe(404);
    expect((await request.get(`${ADMIN_URL}/dashboard/`)).status()).toBe(404);
  });

  test("claims first-run local administrator, saves server public URL, and navigates tabs", async ({ page }) => {
    const health = trackPageHealth(page);
    await page.goto(`${ADMIN_URL}/admin/`);

    await expect(page.getByRole("heading", { name: "Create your administrator account" })).toBeVisible();
    await page.getByLabel("Username").fill(ADMIN_USER);
    await page.getByLabel("Password").fill(ADMIN_PASS);
    await page.getByRole("button", { name: "Create account" }).click();

    await expect(page.getByRole("heading", { name: "Installation setup" })).toBeVisible();
    await page.getByLabel("Public base URL").fill(PUBLIC_URL);
    await page.getByRole("button", { name: "Save and continue" }).first().click();

    await expect(page.getByRole("heading", { name: "Discord", exact: true })).toBeVisible();

    await page.getByRole("button", { name: "Accounts" }).click();
    await expect(page.getByRole("heading", { name: "Dashboard accounts" })).toBeVisible();

    await page.getByRole("button", { name: "Password" }).click();
    await expect(page.getByRole("heading", { name: "Change password" })).toBeVisible();

    health.assertClean();
  });

  test("rejects wrong admin password cleanly and allows re-login", async ({ page }) => {
    const health = trackPageHealth(page, [401]);
    await page.goto(`${ADMIN_URL}/admin/`);

    await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();
    await page.getByLabel("Username").fill(ADMIN_USER);
    await page.getByLabel("Password").fill("wrong-passphrase-123");
    await page.getByRole("button", { name: "Sign in" }).click();

    const alert = page.getByRole("alert");
    await expect(alert).toContainText("The username or password was rejected");
    await expect(alert).not.toContainText("Exception");

    await page.getByLabel("Password").fill(ADMIN_PASS);
    await page.getByRole("button", { name: "Sign in" }).click();
    await expect(page.getByRole("heading", { name: "Installation setup" })).toBeVisible();

    // Sign out cleanly
    await page.getByRole("button", { name: "Sign out" }).click();
    await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();

    health.assertClean();
  });

  test("rejects missing CSRF token on admin mutations and surfaces readable 403 copy in UI", async ({ page, request }) => {
    const noCsrf = await request.post(`${ADMIN_URL}/admin/api/logout`);
    expect(noCsrf.status()).toBe(403);

    const health = trackPageHealth(page, [403]);
    await page.goto(`${ADMIN_URL}/admin/`);
    await page.getByLabel("Username").fill(ADMIN_USER);
    await page.getByLabel("Password").fill(ADMIN_PASS);
    await page.getByRole("button", { name: "Sign in" }).click();
    await expect(page.getByRole("heading", { name: "Installation setup" })).toBeVisible();

    await page.route("**/admin/api/setup/deployment", route => {
      const headers = { ...route.request().headers() };
      for (const key of Object.keys(headers)) {
        if (key.toLowerCase().includes("csrf") || key.toLowerCase().includes("xsrf")) {
          delete headers[key];
        }
      }
      return route.continue({ headers });
    });
    await page.getByRole("button", { name: "Server" }).click();
    await page.getByRole("button", { name: "Save and continue" }).first().click();

    await expect(page.getByRole("alert")).toContainText("The form expired. Reload the console and try again.");
    health.assertClean();
  });

  test("renders public dashboard unconfigured state and OAuth error copy cleanly", async ({ page }) => {
    const health = trackPageHealth(page);
    await page.goto(`${PUBLIC_URL}/dashboard/`);

    await expect(page.getByRole("heading", { name: "Discord dashboard" })).toBeVisible();
    await expect(page.getByText("Discord sign-in is currently unavailable.")).toBeVisible();

    await page.goto(`${PUBLIC_URL}/dashboard/?oauth=expired`);
    await expect(page.getByRole("alert")).toContainText(
      "This Discord authorization attempt expired or was already used. Start again.",
    );

    health.assertClean();
  });

  test("enforces transcript OAuth-unavailable boundary without leaking internals", async ({ page }) => {
    const health = trackPageHealth(page, [503]);
    const resp = await page.goto(`${PUBLIC_URL}/transcripts/guilds/111111111111111111/tickets/1`);
    expect(resp?.status()).toBe(503);

    const text = await page.locator("main").textContent();
    expect(text ?? "").not.toContain("Exception");
    expect(text ?? "").not.toContain("at com.github.");
    health.assertClean();
  });
});
