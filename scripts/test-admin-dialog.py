"""Offline browser check: uv run --with playwright python scripts/test-admin-dialog.py (Chromium installed)."""
import json
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

resources = Path(__file__).resolve().parents[1] / 'server/src/main/resources'
responses = {
    '/v1/me': {'user': {'id': '1', 'handle': 'owner'}},
    '/v1/workspaces': {'workspaces': [{'id': '1', 'name': 'Test', 'scopes': ['workspace:admin']}]},
    '/v1/workspaces/1/agents': {'runners': []},
    '/v1/workspaces/1/default-channels': {'channels': [{'id': '7', 'name': 'general'}]},
}


def serve(route):
    path = urlsplit(route.request.url).path
    if route.request.method == 'POST':
        if path == '/v1/workspaces/1/agent-runners':
            runner = {'id': '2', 'name': route.request.post_data_json['name']}
            responses['/v1/workspaces/1/agents']['runners'].append(runner)
            return route.fulfill(json={'runner': runner, 'code': 'one-time-fixture'})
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
    page.goto('https://orbits.test/admin/index.html#/ws/1/agents')
    guide = page.locator('.runner-guide')
    env = guide.locator('.code').filter(has_text='RUNNER_MODE=paired')
    expect(env).to_be_visible()
    page.context.grant_permissions(['clipboard-read', 'clipboard-write'])
    env.get_by_role('button', name='Copy').click()
    copied = page.evaluate('navigator.clipboard.readText()').splitlines()
    assert 'ORBITS_URL=https://orbits.test' in copied and 'RUNNER_CODE_FILE=/config/runner.code' in copied
    assert 'LLM_API_KEY_FILE=/config/model.token' in copied
    endpoints = guide.locator('details').filter(has_text='Use multiple model endpoints')
    endpoints.locator('summary').click()
    expect(endpoints).to_contain_text('LLM_ENDPOINTS_FILE=/config/llm-endpoints.json')
    endpoints.get_by_role('button', name='Copy').last.click()
    assert json.loads(page.evaluate('navigator.clipboard.readText()')) == [{'url': 'https://second.example.com/v1'}]
    assert guide.evaluate('el => el.scrollWidth <= el.clientWidth')
    page.get_by_role('button', name='Add runner').click()
    page.get_by_label('Runner', exact=True).fill('Local')
    page.get_by_role('button', name='Create').click()
    secret = page.get_by_role('dialog', name='Local')
    expect(secret).to_contain_text('config/runner.code')
    expect(secret).to_contain_text('one-time-fixture')
    secret.get_by_role('button', name='Done').click()
    expect(page.get_by_text('Pairing', exact=True)).to_be_visible()
    expect(page.locator('body')).not_to_contain_text('one-time-fixture')
    responses['/v1/workspaces/1/agents']['runners'][0]['publicKey'] = page.evaluate('''async () => {
        const pair = await crypto.subtle.generateKey({name:'RSA-OAEP', modulusLength:3072,
          publicExponent:new Uint8Array([1,0,1]), hash:'SHA-256'}, false, ['encrypt','decrypt']);
        window.testPrivate = pair.privateKey;
        return btoa(String.fromCharCode(...new Uint8Array(await crypto.subtle.exportKey('spki', pair.publicKey))));
    }''')
    page.get_by_role('button', name='Refresh').click()
    expect(page.get_by_role('button', name='New agent')).to_be_enabled()
    expect(env).to_be_visible()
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
    expect(form).to_contain_text('Leave blank for the runner default')
    with page.expect_request(lambda r: r.method == 'POST') as request:
        save.click()
    assert request.value.post_data_json['modelUrl'] == ''
    expect(alert).to_contain_text('handle is taken')
    alert.get_by_role('button', name='Dismiss').click()
    form.get_by_label('Model base URL').fill('https://second.example.com/v1')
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
    form.get_by_text('Built-in tools', exact=True).click()
    expect(form.get_by_label('Use runner defaults')).to_be_checked()
    form.get_by_label('Use runner defaults').uncheck()
    form.get_by_label('calculator', exact=True).check()
    form.get_by_label('python', exact=True).check()
    form.get_by_text('REST API tools').click()
    form.get_by_role('button', name='Add REST tool').click()
    form.get_by_label('Tool name', exact=True).fill('lookup')
    form.get_by_label('Description', exact=True).fill('Find issue')
    form.get_by_label('GET endpoint').fill('https://api.example.test/issue?key=fixture')
    save.click()
    expect(alert).to_contain_text('without credentials, query or fragment')
    page.keyboard.press('Escape')
    form.get_by_label('GET endpoint').fill('https://api.example.test/issue')
    form.get_by_label('Required query parameters').fill('project, id')
    form.get_by_label('Authentication header').select_option('key')
    form.get_by_label('REST API token').fill('rest-browser-fixture')
    with page.expect_request(lambda r: r.method == 'POST') as request:
        save.click()
    body = request.value.post_data_json
    assert 'rest-browser-fixture' not in request.value.post_data
    assert body['modelUrl'] == 'https://second.example.com/v1' and 'modelKey' not in body
    assert body['builtins'] == {'enabled': ['calculator', 'python']}
    tool, = body['restTools']
    assert tool['query'] == ['project', 'id'] and tool['apiKeyHeader'] and tool['name'] == 'lookup'
    assert page.evaluate('''async key => {
        const label = new TextEncoder().encode('orbits-agent-v1:rest:lookup:key:helper:https://api.example.test/issue');
        const body = await crypto.subtle.decrypt({name:'RSA-OAEP', label}, window.testPrivate, Uint8Array.from(atob(key), c => c.charCodeAt(0)));
        return new TextDecoder().decode(body) === 'rest-browser-fixture';
    }''', tool['key'])
    assert body['replyInChannel'] and body['replyIntervalSeconds'] == 45
    assert body['proactiveChannelIds'] == ['7'] and body['proactiveIntervalMinutes'] == 15
    dm, follow = body['schedules']
    assert dm['dmHandle'] == 'alex' and dm['repeatMinutes'] == 1440 and not dm['paused']
    assert follow == {'channelId': '7', 'paused': True, 'afterSilenceMinutes': 120, 'prompt': 'Check back'}
    expect(alert).to_contain_text('handle is taken')
    page.keyboard.press('Escape')
    expect(form.get_by_role('textbox', name='Member handle without @')).to_have_value('alex')
    assert form.locator('.dialog-main').evaluate('el => el.scrollWidth <= el.clientWidth')
    page.reload()
    expect(guide.locator('summary').first).to_be_visible()
    expect(env).to_be_hidden()
    browser.close()
