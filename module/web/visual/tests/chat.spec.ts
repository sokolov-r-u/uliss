import {expect, test} from '@playwright/test'
import {openRoute} from './routes'

test('a sent message shows what the assistant is doing until its reply starts', async ({page}) => {
    await openRoute(page, '/chats/c1')
    await page.getByRole('textbox', {name: 'Message'}).fill('What music do I like?')
    await page.getByRole('button', {name: 'Send'}).click()

    await expect(page.getByText('What music do I like?')).toBeVisible()
    await expect(page.getByRole('status').filter({hasText: 'searching notes…'})).toBeVisible()
    await expect(page.getByText('thinking…')).toHaveCount(0)
})

test('a chat shows the web search indicator during a lookup', async ({page}) => {
    await openRoute(page, '/chats/c1', 'chatSearch=web')
    const webSearch = page.getByRole('button', {name: 'Web search'})
    await expect(webSearch).toHaveAttribute('aria-pressed', 'false')
    await webSearch.click()
    await expect(webSearch).toHaveAttribute('aria-pressed', 'true')
    await page.getByRole('textbox', {name: 'Message'}).fill('Check the release date')
    await page.getByRole('button', {name: 'Send'}).click()

    await expect(page.getByRole('status').filter({hasText: 'searching the web…'})).toBeVisible()
    await expect(page.getByText('searching notes…')).toHaveCount(0)
    await expect(webSearch).toHaveAttribute('aria-pressed', 'false')
})

test('a message in an older chat moves it to the top of the side navigation', async ({page}) => {
    await openRoute(page, '/chats/c4')
    const recentChats = page.getByRole('tabpanel', {name: 'Recent chats'})
    await expect(recentChats.locator('.side-nav-group').first()).not.toContainText('A walk without the phone')

    await page.getByRole('textbox', {name: 'Message'}).fill('Still thinking about that walk')
    await page.getByRole('button', {name: 'Send'}).click()

    await expect(recentChats.locator('.side-nav-group').first()).toContainText('A walk without the phone')
})

test('Retry regenerates a failed latest reply in place', async ({page}) => {
    await openRoute(page, '/chats/c2')
    await expect(page.getByText('failed to reply')).toBeVisible()

    await page.getByRole('button', {name: 'Retry'}).click()

    await expect(page.getByText('The first attempt already cleared the ground.')).toBeVisible()
    await expect(page.getByText('failed to reply')).toHaveCount(0)
    await expect(page.getByRole('button', {name: 'Retry'})).toHaveCount(0)
    await expect(page.getByText('Why does the second attempt feel easier?')).toHaveCount(1)
    await expect(page.getByRole('textbox', {name: 'Message'})).toBeEnabled()
})

test('a new chat takes its generated title in the header and the side navigation, even after the reply ends', async ({page}) => {
    await openRoute(page, '/chats/new')
    await page.getByRole('textbox', {name: 'Message'}).fill('Ideas for a week in Lisbon\nwith two kids')
    await page.getByRole('button', {name: 'Send'}).click()

    await expect(page.getByText('Start with the dates, then the places.')).toBeVisible()
    const recentChats = page.getByRole('tabpanel', {name: 'Recent chats'})
    await expect(page.getByRole('heading', {name: 'Trip planning'})).toBeVisible()
    await expect(recentChats).toContainText('Trip planning')
    await expect(recentChats).not.toContainText('Ideas for a week in Lisbon')
})

test.describe('chat composer on Android', () => {
    test.use({hasTouch: true, isMobile: true, viewport: {width: 320, height: 640}})

    test('expands on tap and keeps a long draft above the controls after losing focus', async ({page}) => {
        await openRoute(page, '/chats/c1')
        const field = page.getByRole('textbox', {name: 'Message'})
        const webSearch = page.getByRole('button', {name: 'Web search'})
        const mic = page.getByRole('button', {name: 'Voice input'})
        const send = page.getByRole('button', {name: 'Send', exact: true})

        await expect(field).toHaveCSS('height', '34px')
        await field.tap()
        await expect(field).toBeFocused()
        await expect(field).toHaveCSS('height', '54px')

        await field.fill('A short draft')
        await field.blur()
        await expect(field).toHaveCSS('height', '54px')

        await field.fill('A medium draft should wrap across a few lines. '.repeat(3).trim())
        const mediumHeight = await field.evaluate((input) => input.clientHeight)
        expect(mediumHeight).toBeGreaterThan(54)
        expect(mediumHeight).toBeLessThan(134)

        const draft = 'A long draft wraps without explicit line breaks. '.repeat(24).trim()
        await field.fill(draft)
        await expect(field).toHaveCSS('height', '134px')
        await expect.poll(() => field.evaluate((input) => {
            input.scrollTop = input.scrollHeight
            return input.scrollTop
        })).toBeGreaterThan(0)
        await field.blur()
        await expect(field).toHaveValue(draft)
        await expect(field).toHaveCSS('height', '134px')

        const fieldBox = (await field.boundingBox())!
        const webSearchBox = (await webSearch.boundingBox())!
        const micBox = (await mic.boundingBox())!
        const sendBox = (await send.boundingBox())!
        expect(fieldBox.y + fieldBox.height).toBeLessThan(webSearchBox.y)
        expect(webSearchBox.y).toBe(micBox.y)
        expect(webSearchBox.y).toBe(sendBox.y)
        expect(fieldBox.x).toBe(webSearchBox.x)
        expect(micBox.x + micBox.width).toBeLessThan(sendBox.x)
        expect(fieldBox.x + fieldBox.width).toBe(sendBox.x + sendBox.width)
        expect(await field.evaluate((input) => input.scrollWidth <= input.clientWidth)).toBe(true)
        expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(320)

        await webSearch.tap()
        await expect(webSearch).toHaveAttribute('aria-pressed', 'true')
        await expect(field).toHaveValue(draft)
        await field.fill('')
        await field.blur()
        await expect(field).toHaveCSS('height', '34px')
    })
})

test('the desktop composer starts at two lines and has a visible keyboard focus outline', async ({page}) => {
    await openRoute(page, '/chats/new')
    const field = page.getByRole('textbox', {name: 'Message'})
    await expect(field).toHaveCSS('height', '54px')
    await expect(field).toHaveCSS('outline-style', 'none')
    // Enter the field by keyboard from the following control in the tab order.
    await page.getByRole('button', {name: 'Web search'}).focus()
    await page.keyboard.press('Shift+Tab')
    await expect(field).toBeFocused()
    await expect(field).toHaveCSS('outline-style', 'solid')
    await expect(field).toHaveCSS('outline-width', '1px')
    await expect(field).toHaveCSS('outline-offset', '-1px')
})
