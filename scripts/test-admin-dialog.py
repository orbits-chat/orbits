"""Offline browser check: uv run --with playwright python scripts/test-admin-dialog.py (Chromium installed)."""
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

resources = Path(__file__).resolve().parents[1] / 'server/src/main/resources'
responses = {
    '/v1/me': {'user': {'id': '1', 'handle': 'owner'}},
    '/v1/workspaces': {'workspaces': [{'id': '1', 'name': 'Test', 'scopes': ['workspace:admin']}]},
    '/v1/workspaces/1/agents': {'runners': [{'id': '2', 'name': 'Local', 'publicKey': 'paired'}]},
    '/v1/workspaces/1/default-channels': {},
}


def serve(route):
    path = urlsplit(route.request.url).path
    if route.request.method == 'POST':
        return route.fulfill(status=400, json={'message': 'handle is taken'})
    if path in responses:
        return route.fulfill(json=responses[path])
    asset = (resources / path.lstrip('/')).resolve()
    if asset.is_relative_to(resources) and asset.is_file():
        return route.fulfill(path=asset)
    route.abort()


with sync_playwright() as pw:
    browser = pw.chromium.launch()
    page = browser.new_page(locale='en-US', viewport={'width': 390, 'height': 640})
    page.route('**/*', serve)
    page.add_init_script("localStorage.setItem('token', 'test')")
    page.goto('http://orbits.test/admin/index.html#/ws/1/agents')
    page.get_by_role('button', name='New agent').click()
    form = page.get_by_role('dialog', name='New agent')
    alert = page.get_by_role('alertdialog', name='Error')
    handle = form.get_by_label('Handle', exact=True)
    save = form.get_by_role('button', name='Save')
    handle.fill('@helper')  # Model is missing too: only the first error should open.
    save.click()
    expect(alert).to_contain_text('Omit @')
    page.keyboard.press('Escape')
    expect(handle).to_be_focused()
    handle.fill('helper')
    form.get_by_label('Model ID').fill('test-model')
    save.click()
    expect(alert).to_contain_text('handle is taken')
    alert.get_by_role('button', name='Dismiss').click()
    expect(handle).to_have_value('helper')
    expect(save).to_be_enabled()
    browser.close()
