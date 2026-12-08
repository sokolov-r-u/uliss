import {expect, type Locator, type Page, test} from '@playwright/test'
import {openRoute} from './routes'

const summaryDialog = (page: Page) => page.getByRole('dialog', {name: 'Create a summary note?'})
/** The same dialog on its "Choose a place" step. */
const placeStep = (page: Page) => page.getByRole('dialog', {name: 'Choose a place'})

async function sizeOf(dialog: Locator) {
    const box = await dialog.boundingBox()
    expect(box).not.toBeNull()
    return {width: Math.round(box?.width ?? 0), height: Math.round(box?.height ?? 0)}
}

async function openConstellations(page: Page) {
    await page.getByRole('link', {name: 'Constellations'}).first().click()
    await expect(page.getByRole('list', {name: 'Constellations'})).toBeVisible()
}

const treeRow = (page: Page, name: string) => page.getByRole('list', {name: 'Constellations'})
    .getByRole('button', {name: new RegExp(`^${name}`)})

test('the first summary goes into the branch picked before it starts', async ({page}) => {
    await openRoute(page, '/chats/c1')
    await page.getByRole('button', {name: 'Summarize'}).click()
    const dialog = summaryDialog(page)
    await dialog.getByRole('button', {name: 'Place: Choose a place'}).click()
    const step = placeStep(page)
    await step.getByRole('button', {name: /^Music/}).click()
    await step.getByRole('button', {name: /^Jazz/}).click()
    await step.getByRole('button', {name: 'Put in Jazz'}).click()
    await expect(dialog.getByRole('button', {name: 'Place: Music › Jazz'})).toBeFocused()
    await dialog.getByRole('button', {name: 'Summarize', exact: true}).click()

    await expect(page.getByRole('status', {name: 'Summary note'})).toContainText('Uliss is writing a note')
    await expect(dialog).toHaveCount(0)

    await openConstellations(page)
    await expect(treeRow(page, 'Music')).toContainText('1')
    await treeRow(page, 'Music').click()
    await treeRow(page, 'Jazz').click()
    await expect(page.getByRole('complementary', {name: 'Sub-constellation'}))
        .toContainText('Constraints and the small room')
})

test('creation controls stay reachable in the narrow place picker', async ({page}) => {
    await page.setViewportSize({width: 390, height: 720})
    await openRoute(page, '/chats/c1', 'longMusicBranch')
    await page.getByRole('button', {name: 'Summarize'}).click()
    const dialog = summaryDialog(page)
    await dialog.getByRole('button', {name: 'Place: Choose a place'}).click()
    const step = placeStep(page)
    const tree = step.getByRole('list')
    const rootAction = step.getByRole('button', {name: '+ New constellation'})

    await tree.getByRole('button', {name: /^Music/}).click()
    const childAction = tree.getByRole('button', {name: 'New constellation in Music'})
    await expect(childAction).toBeInViewport()
    await childAction.press('Enter')
    const childName = tree.getByRole('textbox', {name: 'New constellation in Music'})
    await expect(childName).toBeFocused()
    const firstChild = tree.getByRole('button', {name: /^Jazz/})
    await expect.poll(async () => (await childName.boundingBox())!.y < (await firstChild.boundingBox())!.y).toBe(true)
    await childName.fill('Rock')
    await tree.getByRole('button', {name: 'Create', exact: true}).click()
    await expect(step.getByRole('button', {name: 'Put in Rock'})).toBeEnabled()

    const rootPosition = await rootAction.boundingBox()
    expect(await tree.evaluate((element) => {
        element.scrollTop = element.scrollHeight
        return element.scrollTop
    })).toBeGreaterThan(0)
    await expect(rootAction).toBeInViewport()
    expect(await rootAction.boundingBox()).toEqual(rootPosition)
    await rootAction.press('Enter')
    const rootName = step.getByRole('textbox', {name: 'New constellation', exact: true})
    await expect(rootName).toBeFocused()
    await rootName.fill('Books')
    await rootName.press('Enter')
    await expect(step.getByRole('button', {name: 'Put in Books'})).toBeEnabled()
    await tree.getByRole('button', {name: 'Collapse Music'}).click()
    await expect(tree.getByRole('button', {name: /^Rock/})).toHaveCount(0)
    await expect(tree.getByRole('button', {name: /^Books/})).toBeVisible()
    await step.getByRole('button', {name: 'Put in Books'}).click()
    await expect(dialog.getByRole('button', {name: 'Place: Books'})).toBeFocused()
})

test('a summary with an empty place has none', async ({page}) => {
    await openRoute(page, '/chats/c1')
    await page.getByRole('button', {name: 'Summarize'}).click()
    await summaryDialog(page).getByRole('button', {name: 'Summarize', exact: true}).click()
    await expect(page.getByRole('status', {name: 'Summary note'})).toContainText('Uliss is writing a note')

    await openConstellations(page)
    await treeRow(page, 'Without constellation').click()
    await expect(page.getByRole('complementary', {name: 'Without constellation'}))
        .toContainText('Constraints and the small room')
})

test('a constellation created in the picker takes the summary', async ({page}) => {
    await openRoute(page, '/chats/c1')
    await page.getByRole('button', {name: 'Summarize'}).click()
    const dialog = summaryDialog(page)
    await dialog.getByRole('button', {name: 'Place: Choose a place'}).click()
    const step = placeStep(page)
    await step.getByRole('textbox', {name: 'Find a place…'}).fill('Rock')
    await step.getByRole('button', {name: 'Create “Rock”'}).click()
    await step.getByRole('button', {name: 'Put in Rock'}).click()
    await dialog.getByRole('button', {name: 'Summarize', exact: true}).click()
    await expect(page.getByRole('status', {name: 'Summary note'})).toBeVisible()

    await openConstellations(page)
    await expect(treeRow(page, 'Rock')).toContainText('1')
})

test('a chat that already has a note adds to it without the picker', async ({page}) => {
    await openRoute(page, '/chats/c1', 'summary=old')
    await page.getByRole('button', {name: 'Summarize'}).click()

    const dialog = page.getByRole('dialog', {name: 'Summarize?'})
    await expect(dialog.getByRole('radio', {name: /^Add to “The empty room”/})).toHaveAttribute('aria-checked', 'true')
    await expect(dialog.getByRole('button', {name: /^Place:/})).toHaveCount(0)
    await dialog.getByRole('button', {name: 'Add to note'}).click()
    await expect(page.getByRole('status', {name: 'Summary note'})).toContainText('Uliss is updating the note')
})

test('a repeated summary keeps one card size from the choice to the new note under the main one', async ({page}) => {
    await openRoute(page, '/chats/c1', 'summary=old')
    await page.getByRole('button', {name: 'Summarize'}).click()
    const choice = page.getByRole('dialog', {name: 'Summarize?'})
    const size = await sizeOf(choice)

    await choice.getByRole('radio', {name: /^New note/}).click()
    await expect(choice.getByRole('button', {name: 'Next'})).toBeVisible()
    expect(await sizeOf(choice)).toEqual(size)

    await choice.getByRole('button', {name: 'Next'}).click()
    const newNote = page.getByRole('dialog', {name: 'New note'})
    await expect(newNote.getByRole('button', {name: /^Place: .*The empty room$/})).toBeVisible()
    expect(await sizeOf(newNote)).toEqual(size)

    await newNote.getByRole('button', {name: 'Back'}).click()
    await expect(choice.getByRole('radio', {name: /^New note/})).toHaveAttribute('aria-checked', 'true')
    expect(await sizeOf(choice)).toEqual(size)

    await choice.getByRole('button', {name: 'Next'}).click()
    await newNote.getByRole('button', {name: 'Summarize'}).click()
    await expect(page.getByRole('status', {name: 'Summary note'})).toContainText('Uliss is writing a note')
})

test('a new note keeps its card size when the request fails', async ({page}) => {
    await openRoute(page, '/chats/c1', 'summary=old')
    await page.getByRole('button', {name: 'Summarize'}).click()
    const choice = page.getByRole('dialog', {name: 'Summarize?'})
    await choice.getByRole('radio', {name: /^New note/}).click()
    await choice.getByRole('button', {name: 'Next'}).click()
    const newNote = page.getByRole('dialog', {name: 'New note'})
    await expect(newNote.getByRole('button', {name: /^Place: .*The empty room$/})).toBeVisible()
    const size = await sizeOf(newNote)
    await page.evaluate(() => sessionStorage.setItem('visual.summary', 'fail-once'))

    await newNote.getByRole('button', {name: 'Summarize'}).click()

    await expect(newNote.getByText('Something went wrong on our side. Try again in a moment.')).toBeVisible()
    expect(await sizeOf(newNote)).toEqual(size)
})

test('choosing a place is a step of the same dialog: same size, Back and Escape return', async ({page}) => {
    await page.setViewportSize({width: 1280, height: 800})
    await openRoute(page, '/chats/c1')
    await page.getByRole('button', {name: 'Summarize'}).click()
    const dialog = summaryDialog(page)
    const initial = await sizeOf(dialog)

    await dialog.getByRole('button', {name: 'Place: Choose a place'}).click()
    const step = placeStep(page)
    await expect(step.getByRole('textbox', {name: 'Find a place…'})).toBeFocused()
    expect(await sizeOf(step)).toEqual(initial)

    await step.getByRole('button', {name: 'Back'}).click()
    await expect(dialog.getByRole('button', {name: 'Place: Choose a place'})).toBeFocused()
    await dialog.getByRole('button', {name: 'Place: Choose a place'}).click()
    // the first Escape steps back, the second closes the dialog without a note
    await page.keyboard.press('Escape')
    await expect(dialog).toBeVisible()
    expect(await sizeOf(dialog)).toEqual(initial)
    await page.keyboard.press('Escape')
    await expect(dialog).toHaveCount(0)
    await expect(page.getByRole('status', {name: 'Summary note'})).toHaveCount(0)
})

test('the creation action and place tree fill the step in the dialog', async ({page}) => {
    await page.setViewportSize({width: 1280, height: 800})
    await openRoute(page, '/chats/c1')
    await page.getByRole('button', {name: 'Summarize'}).click()
    await summaryDialog(page).getByRole('button', {name: 'Place: Choose a place'}).click()
    const step = placeStep(page)
    const list = await step.getByRole('list').boundingBox()
    const rootAction = await step.getByRole('button', {name: '+ New constellation'}).boundingBox()
    const confirm = await step.getByRole('button', {name: 'Select a place'}).boundingBox()

    // The tree fills the space between the pinned action and the confirmation footer.
    expect(list!.y).toBeGreaterThanOrEqual(rootAction!.y + rootAction!.height)
    expect(list!.height).toBeGreaterThan(0)
    expect(confirm!.y - (list!.y + list!.height)).toBeCloseTo(9)
})

