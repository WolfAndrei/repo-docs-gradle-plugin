/*
 * Copyright 2026 Andrei Volkau
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import assert from "node:assert/strict";
import {after, before, test} from "node:test";
import {chromium} from "playwright";

const site = new URL("../../../build/documentation-site-tests/markdownDiagrams/build/repo-docs/", import.meta.url);
const diagramPage = new URL("documentation/lib/how-to/diagrams.html", site);
let browser;

before(async () => { browser = await chromium.launch(); });
after(async () => { await browser?.close(); });

test("the fence and the link each open in the diagram viewer", async () => {
    const page = await browser.newPage();
    try {
        await page.goto(diagramPage.href);
        const diagrams = page.locator(".content .diagram");
        assert.equal(await diagrams.count(), 2);
        for (const diagram of await diagrams.all()) {
            assert.ok(await diagram.locator(".diagram-stage img").evaluate(img => img.naturalWidth > 0));
            for (const action of ["in", "out", "fit", "full"]) {
                assert.ok(await diagram.locator(`button[data-action="${action}"]`).isVisible());
            }
        }
    } finally {
        await page.close();
    }
});

function diagramGeometry(diagram) {
    return diagram.evaluate(figure => {
        const viewport = figure.querySelector(".diagram-viewport").getBoundingClientRect();
        const image = figure.querySelector(".diagram-stage img").getBoundingClientRect();
        return {
            x: image.left - viewport.left, y: image.top - viewport.top,
            width: image.width, height: image.height,
            label: figure.querySelector(".diagram-scale").textContent
        };
    });
}

test("reset restores the initial size and position after zoom and drag", async () => {
    const page = await browser.newPage();
    try {
        await page.goto(new URL("dialog.html", diagramPage).href);
        await page.getByRole("button", {name: "Open sequence"}).click();
        const diagram = page.locator(".content .diagram").first();
        await page.waitForFunction(() => {
            const stage = document.querySelector("dialog .diagram-stage");
            return stage && stage.style.transform && stage.getBoundingClientRect().width > 0;
        });
        for (const full of [false, true]) {
            if (full) await diagram.locator("[data-action=full]").click();
            const initial = await diagramGeometry(diagram);
            await diagram.locator("[data-action=fit]").click();
            assert.deepEqual(await diagramGeometry(diagram), initial);
            assert.ok(initial.width > 0 && initial.height > 0);
            await diagram.locator("[data-action=in]").click();
            const enlarged = await diagramGeometry(diagram);
            assert.ok(enlarged.width > initial.width);
            const box = await diagram.locator(".diagram-viewport").boundingBox();
            const x = box.x + box.width / 2;
            const y = box.y + box.height / 2;
            await page.mouse.move(x, y);
            await page.mouse.down();
            await page.mouse.move(x + 45, y + 24);
            await page.mouse.up();
            assert.notEqual((await diagramGeometry(diagram)).x, enlarged.x);
            for (let click = 0; click < 2; click++) {
                await diagram.locator("[data-action=fit]").click();
                assert.deepEqual(await diagramGeometry(diagram), initial);
            }
        }
    } finally {
        await page.close();
    }
});

test("fit to width fills the viewport and reset restores the original view", async () => {
    const page = await browser.newPage();
    try {
        await page.goto(diagramPage.href);
        const diagram = page.locator(".content .diagram").first();
        for (const full of [false, true]) {
            if (full) await diagram.locator("[data-action=full]").click();
            const initial = await diagramGeometry(diagram);
            const button = diagram.getByRole("button", {name: "По ширине", exact: true});
            assert.ok(await button.isVisible(), "fit-to-width button");
            await button.click();
            const fitted = await diagramGeometry(diagram);
            const viewport = await diagram.locator(".diagram-viewport").boundingBox();
            assert.ok(Math.abs(fitted.x - 16) < 1);
            assert.ok(Math.abs(fitted.width - (viewport.width - 32)) < 1);
            assert.ok(Math.abs(fitted.height - fitted.width * initial.height / initial.width) < 1);
            await diagram.locator("[data-action=fit]").click();
            assert.deepEqual(await diagramGeometry(diagram), initial);
        }
    } finally {
        await page.close();
    }
});

test("Markdown contents links scroll the requested heading into view", async () => {
    const page = await browser.newPage();
    const contents = new URL("documentation/contents.html", site);
    try {
        const cases = [
            [contents, "main", "Простой переход", 0],
            [contents, "main", "Ссылка GitHub", 0],
            [contents, "main", "Раздел с номером", 3],
            [contents, "main", "Повтор", 2],
            [new URL("documentation/index.html", site), "main", "К разделу", 2],
            [new URL("documentation/index.html", site), ".sidebar", "К разделу", 2]
        ];
        for (const [url, container, label, index] of cases) {
            await page.goto(url.href);
            const link = page.locator(container).getByRole("link", {name: label, exact: true});
            assert.ok(await link.isVisible(), label);
            await link.click();
            const target = page.locator("main h2").nth(index);
            const visible = await target.evaluate(heading => {
                const bounds = heading.getBoundingClientRect();
                const header = document.querySelector(".site-header").getBoundingClientRect();
                return heading.matches(":target") && bounds.top >= header.bottom && bounds.bottom <= innerHeight;
            });
            assert.ok(visible, label);
        }
    } finally {
        await page.close();
    }
});

test("interactive contents links bring frame headings into the site viewport", async () => {
    const page = await browser.newPage();
    try {
        await page.goto(new URL("documentation/guide.html", site).href);
        const frame = page.frameLocator(".interactive-frame");
        for (const id of ["second", "second", "first"]) {
            await frame.locator('a[href="#' + id + '"]').click();
            await page.waitForFunction(() => scrollY > 900, null, {timeout: 3000});
            const target = await frame.locator("#" + id).boundingBox();
            const header = await page.locator(".site-header").boundingBox();
            assert.ok(target.y >= header.y + header.height - 1 && target.y + target.height <= page.viewportSize().height, id);
        }
    } finally {
        await page.close();
    }
});

test("wide mode uses the window width and restores the previous zoom and position", async () => {
    const page = await browser.newPage({viewport: {width: 1280, height: 720}});
    try {
        await page.goto(diagramPage.href);
        const diagram = page.locator(".diagram").first();
        const area = diagram.locator(".diagram-viewport");
        const wide = diagram.getByRole("button", {name: "По ширине", exact: true});
        await diagram.locator("[data-action=in]").click();
        await diagram.press("ArrowRight");
        const initial = await diagramGeometry(diagram);
        const original = await area.boundingBox();
        assert.ok(original.x > 0 && original.width < 1280);
        for (const exit of ["button", "Escape"]) {
            await wide.click();
            const expanded = await area.boundingBox();
            assert.equal(expanded.x, 0);
            assert.equal(expanded.width, await page.evaluate(() => document.documentElement.clientWidth));
            assert.equal(await wide.getAttribute("aria-pressed"), "true");
            const fitted = await diagramGeometry(diagram);
            assert.ok(Math.abs(fitted.width - expanded.width + 32) < 1);
            assert.ok(Math.abs(fitted.height / fitted.width - initial.height / initial.width) < 0.001);
            const scroll = await page.evaluate(() => scrollY);
            await page.mouse.move(100, 400);
            await page.mouse.wheel(0, 160);
            await page.waitForFunction(previous => scrollY > previous, scroll);
            if (exit === "button") await wide.click();
            else await page.keyboard.press("Escape");
            assert.equal(await wide.getAttribute("aria-pressed"), "false");
            assert.deepEqual(await diagramGeometry(diagram), initial);
            assert.deepEqual(await area.boundingBox(), original);
            assert.ok(await diagram.evaluate(figure => !!figure.closest("main")));
        }
    } finally {
        await page.close();
    }
});
