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
