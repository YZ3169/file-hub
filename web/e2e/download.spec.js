import { expect, test } from '@playwright/test'

const MSI_SHA256 = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
const ZIP_SHA256 = 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'
const STANDALONE_MSI_SHA256 = 'cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc'
const STANDALONE_ZIP_SHA256 = 'dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd'

function mockGithubLatestRelease(page) {
  return page.route('https://api.github.com/repos/YZ3169/file-hub/releases/latest', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        tag_name: 'v1.1.1',
        draft: false,
        prerelease: false,
        published_at: '2026-12-02T12:00:00Z',
        assets: [
          {
            name: 'FileHub-1.1.1.msi',
            state: 'uploaded',
            size: 52428800,
            digest: `sha256:${STANDALONE_MSI_SHA256}`,
            browser_download_url:
              'https://github.com/YZ3169/file-hub/releases/download/v1.1.1/FileHub-1.1.1.msi',
          },
          {
            name: 'FileHub-1.1.1-portable.zip',
            state: 'uploaded',
            size: 47185920,
            digest: `sha256:${STANDALONE_ZIP_SHA256}`,
            browser_download_url:
              'https://github.com/YZ3169/file-hub/releases/download/v1.1.1/FileHub-1.1.1-portable.zip',
          },
        ],
      }),
    }),
  )
}

test.describe('客户端下载页', () => {
  test('无联机安装包时隐藏联机区，且 CSP 放行 GitHub Releases 查询', async ({ page }) => {
    const cspViolations = []
    page.on('pageerror', (err) => cspViolations.push(err.message))
    await page.addInitScript(() => {
      window.__cspViolations = []
      document.addEventListener('securitypolicyviolation', (event) => {
        window.__cspViolations.push(`${event.violatedDirective}:${event.blockedURI}`)
      })
    })

    await page.route('**/downloads/**', (route) =>
      route.fulfill({
        status: 404,
        contentType: 'application/json',
        body: JSON.stringify({ code: 40400, message: '资源不存在' }),
      }),
    )
    await mockGithubLatestRelease(page)

    await page.goto('/download.html')

    await expect(page.locator('#version')).toHaveText('最新正式版 v1.1.1')
    await expect(page.locator('#msi-meta')).toContainText('FileHub-1.1.1.msi · 50.0 MB')
    await expect(page.locator('#msi-digest')).toHaveText(STANDALONE_MSI_SHA256)
    await expect(page.locator('#online-packages')).toBeHidden()
    await expect(page.locator('#online-msi-card')).toBeHidden()
    await expect(page.locator('#online-zip-card')).toBeHidden()

    const recordedViolations = await page.evaluate(() => window.__cspViolations)
    expect(recordedViolations).toEqual([])
    expect(cspViolations).toEqual([])
  })

  test('同时存在 MSI 与 ZIP 时显示双卡片、体积与 SHA-256 校验值', async ({ page }) => {
    await mockGithubLatestRelease(page)
    await page.route('**/downloads/FileHub-client.msi', (route) =>
      route.fulfill({
        status: 200,
        headers: {
          'content-type': 'application/x-msdownload',
          'content-length': String(905216),
        },
        body: route.request().method() === 'HEAD' ? '' : Buffer.alloc(16),
      }),
    )
    await page.route('**/downloads/FileHub-client-win64.zip', (route) =>
      route.fulfill({
        status: 200,
        headers: {
          'content-type': 'application/zip',
          'content-length': String(295156),
        },
        body: route.request().method() === 'HEAD' ? '' : Buffer.alloc(16),
      }),
    )
    await page.route('**/downloads/SHA256SUMS', (route) =>
      route.fulfill({
        status: 200,
        contentType: 'text/plain; charset=utf-8',
        body: `${MSI_SHA256} *FileHub-client.msi\n${ZIP_SHA256}  FileHub-client-win64.zip\n`,
      }),
    )

    await page.goto('/download.html')

    await expect(page.locator('#online-packages')).toBeVisible()
    await expect(page.locator('#online-msi-card')).toBeVisible()
    await expect(page.locator('#online-zip-card')).toBeVisible()
    await expect(page.locator('#online-msi-meta')).toHaveText('FileHub-client.msi · 884 KB')
    await expect(page.locator('#online-zip-meta')).toHaveText('FileHub-client-win64.zip · 288 KB')
    await expect(page.locator('#online-msi-checksum')).toBeVisible()
    await expect(page.locator('#online-zip-checksum')).toBeVisible()
    await expect(page.locator('#online-msi-digest')).toHaveText(MSI_SHA256)
    await expect(page.locator('#online-zip-digest')).toHaveText(ZIP_SHA256)
  })

  test('缺少 MSI 仅存在 ZIP 时只展示 ZIP 卡片并高亮推荐样式', async ({ page }) => {
    await mockGithubLatestRelease(page)
    await page.route('**/downloads/FileHub-client.msi', (route) =>
      route.fulfill({
        status: 404,
        contentType: 'application/json',
        body: JSON.stringify({ code: 40400, message: '资源不存在' }),
      }),
    )
    await page.route('**/downloads/FileHub-client-win64.zip', (route) =>
      route.fulfill({
        status: 200,
        headers: {
          'content-type': 'application/zip',
          'content-length': String(295156),
        },
        body: route.request().method() === 'HEAD' ? '' : Buffer.alloc(16),
      }),
    )
    await page.route('**/downloads/SHA256SUMS', (route) =>
      route.fulfill({
        status: 200,
        contentType: 'text/plain; charset=utf-8',
        body: `${ZIP_SHA256}  FileHub-client-win64.zip\n`,
      }),
    )

    await page.goto('/download.html')

    await expect(page.locator('#online-packages')).toBeVisible()
    await expect(page.locator('#online-zip-card')).toBeVisible()
    await expect(page.locator('#online-zip-card')).toHaveClass(/recommended/)
    await expect(page.locator('#online-msi-card')).toBeHidden()
  })
})
