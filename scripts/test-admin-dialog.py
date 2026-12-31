"""Offline browser check: uv run --with playwright python scripts/test-admin-dialog.py (Chromium installed)."""
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

resources = Path(__file__).resolve().parents[1] / 'server/src/main/resources'
responses = {
    '/v1/me': {'user': {'id': '1', 'handle': 'owner'}},
    '/v1/workspaces': {'workspaces': [{'id': '1', 'name': 'Test', 'scopes': ['workspace:admin']}]},
    '/v1/workspaces/1/agents': {'runners': [{'id': '2', 'name': 'Local', 'publicKey': 'paired'}]},
    '/v1/workspaces/1/default-channels': {'channels': [{'id': '7', 'name': 'general'}]},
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
    form.get_by_text('Channel replies and participation').click()
    form.get_by_label('Reply in the main timeline').check()
    form.get_by_label('Minimum gap between mention replies').fill('45')
    form.get_by_label('Participate without a mention').check()
    form.get_by_label('Minimum interval per channel').fill('15')
    save.click()
    expect(alert).to_contain_text('Select a channel')
    page.keyboard.press('Escape')
    form.locator('details').get_by_label('#general').check()
    form.get_by_label('Allow all unencrypted').check()
    form.get_by_text('Proactive DMs, channel posts').click()
    form.get_by_role('button', name='Add schedule').click()
    form.get_by_label('Destination').select_option('dm')
    form.get_by_label('Member handle without @').fill('alex')
    form.get_by_label('First send').fill('2030-01-01T09:30')
    form.get_by_label('Repeat every').fill('1440')
    form.get_by_label('Message instructions').fill('Daily briefing')
    form.get_by_role('button', name='Add follow-up').click()
    form.get_by_label('Destination').last.select_option('7')
    form.get_by_label('Minutes of silence').fill('120')
    form.get_by_label('Message instructions').last.fill('Check back')
    form.get_by_label('Follow-up enabled').uncheck()
    with page.expect_request(lambda r: r.method == 'POST') as request:
        save.click()
    body = request.value.post_data_json
    assert body['replyInChannel'] and body['replyIntervalSeconds'] == 45
    assert body['proactiveChannelIds'] == ['7'] and body['proactiveIntervalMinutes'] == 15
    dm, follow = body['schedules']
    assert dm['dmHandle'] == 'alex' and dm['repeatMinutes'] == 1440 and not dm['paused']
    assert follow == {'channelId': '7', 'paused': True, 'afterSilenceMinutes': 120, 'prompt': 'Check back'}
    expect(alert).to_contain_text('handle is taken')
    page.keyboard.press('Escape')
    expect(form.get_by_role('textbox', name='Member handle without @')).to_have_value('alex')
    assert form.locator('.dialog-main').evaluate('el => el.scrollWidth <= el.clientWidth')
    browser.close()
