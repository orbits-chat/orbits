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
    if route.request.method == 'PUT' and path == '/v1/admin/llm':
        update = route.request.post_data_json
        state = responses[path]
        assert update['revision'] == state['revision']
        state.update(revision=str(int(state['revision']) + 1), model=update['model'], enabled=update['enabled'], answersEnabled=update['answersEnabled'],
                     keyStored=not update['clearKey'] and (bool(update['apiKey']) or state.get('keyStored', False)))
        return route.fulfill(json=state)
    if route.request.method == 'PUT' and path.endswith('/tools'):
        update = route.request.post_data_json
        agent = next(a for a in responses['/v1/workspaces/1/agents']['agents'] if a['user']['id'] == path.split('/')[-2])
        if update['revision'] != agent['revision']:
            return route.fulfill(status=400, json={'message': 'agent changed'})
        agent['revision'] = str(int(agent['revision']) + 1)
        agent['spec'].pop('builtins', None)
        agent['spec'].update({k: v for k, v in update.items() if k != 'revision'})
        return route.fulfill(json=agent)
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
    expect(page.locator('.tool-panel')).to_contain_text('No inventory reported')
    roster = responses['/v1/workspaces/1/agents']
    roster['runners'][0]['catalog'] = {
        'installed': ['calculator', 'python', 'web_search', 'double_value'], 'ready': ['web_search', 'calculator', 'double_value'],
        'grants': {'3': {'enabled': ['calculator']}}, 'managed': ['web_search', 'double_value'],
        'hostedOpenai': True, 'mcp': ['read_docs'], 'restEndpoints': 1,
    }
    roster['runners'].append({'id': '8', 'name': 'Remote', 'publicKey': 'test', 'catalog': {'installed': ['remote_only']}})
    roster['agents'] = [
        {'revision': '7', 'user': {'id': '3', 'handle': 'helper'}, 'spec': {'runnerId': '2', 'model': 'local',
          'handle': 'helper', 'tools': ['read_docs'], 'skills': {'test': 'instructions'}, 'restTools': [tool]}},
        {'revision': '1', 'user': {'id': '4', 'handle': 'hosted'}, 'spec': {'runnerId': '2', 'model': 'hosted',
          'modelUrl': 'https://api.openai.com/v1/', 'handle': 'hosted'}},
    ]
    page.get_by_role('button', name='Refresh').click()
    local = page.locator('.tool-panel').first
    remote = page.locator('.tool-panel').last
    expect(remote).to_contain_text('remote_only')
    expect(remote).not_to_contain_text('@helper')
    expect(local).not_to_contain_text('remote_only')
    page.get_by_role('button', name='New agent').click()
    form.get_by_text('Built-in tools', exact=True).click()
    expect(form).to_contain_text('Search terms may be sent')
    form.get_by_label('Model base URL').fill('https://api.openai.com/v1')
    expect(form.get_by_label('web_search', exact=True)).to_be_hidden()
    form.get_by_label('Model base URL').fill('https://model.example/v1')
    expect(form.get_by_label('web_search', exact=True)).to_be_visible()
    form.get_by_label('Runner', exact=True).select_option('8')
    expect(form.get_by_label('remote_only', exact=True)).to_be_disabled()
    expect(form.get_by_label('web_search', exact=True)).to_have_count(0)
    page.keyboard.press('Escape')
    expect(local.get_by_role('listitem').filter(has_text='calculator')).to_contain_text('@helper')
    expect(local.get_by_role('listitem').filter(has_text='python')).to_contain_text('Setup required')
    local.get_by_role('button', name='@helper').click()
    access = page.get_by_role('dialog', name='Tool access · @helper')
    expect(access.get_by_label('calculator', exact=True)).to_be_checked()
    access.get_by_label('Use runner defaults').uncheck()
    expect(access.get_by_label('python', exact=True)).to_be_disabled()
    for name in ['web_search', 'double_value']:
        access.get_by_label(name, exact=True).check()
    for name in ['MCP: read_docs', 'REST: lookup', 'Markdown skills: load_skill']:
        access.get_by_label(name, exact=True).uncheck()
    assert access.locator('.dialog-main').evaluate('el => el.scrollWidth <= el.clientWidth')
    with page.expect_request(lambda r: r.method == 'PUT') as request:
        access.get_by_role('button', name='Save').click()
    assert request.value.url.endswith('/agents/3/tools')
    assert request.value.post_data_json == {'revision': '7', 'builtins': {'enabled': ['calculator', 'web_search', 'double_value']},
                                            'disabledTools': ['read_docs', 'lookup', 'load_skill']}
    expect(local.get_by_role('listitem').filter(has_text='double_value')).to_contain_text('@helper')
    expect(local.get_by_role('listitem').filter(has_text='lookup')).not_to_contain_text('@helper')
    local.get_by_role('button', name='@hosted').click()
    hosted = page.get_by_role('dialog', name='Tool access · @hosted')
    expect(hosted.get_by_label('web_search', exact=True)).to_be_hidden()
    hosted.get_by_label('OpenAI: web_search').uncheck()
    with page.expect_request(lambda r: r.method == 'PUT') as request:
        hosted.get_by_role('button', name='Save').click()
    assert request.value.post_data_json == {'revision': '1', 'disabledTools': ['web_search']}
    expect(local.get_by_role('listitem').filter(has_text='OpenAI')).not_to_contain_text('@hosted')
    local.get_by_role('button', name='@helper').click()
    expect(access.get_by_label('web_search', exact=True)).to_be_checked()
    expect(access.get_by_label('REST: lookup')).not_to_be_checked()
    for name in ['calculator', 'web_search', 'double_value']:
        access.get_by_label(name, exact=True).uncheck()
    with page.expect_request(lambda r: r.method == 'PUT') as request:
        access.get_by_role('button', name='Save').click()
    assert request.value.post_data_json['builtins'] == {'enabled': []}
    expect(local.get_by_role('listitem').filter(has_text='calculator')).not_to_contain_text('@helper')
    guide.locator('summary').first.click()
    for title, snippet in [('Set up tool access', 'compose.search.yaml'), ('Advanced: add', 'def double_value(value):')]:
        group = guide.locator('details').filter(has_text=title)
        group.locator('summary').click()
        expect(group).to_contain_text(snippet)
    assert guide.evaluate('el => el.scrollWidth <= el.clientWidth')
    expect(page.get_by_role('heading', name='Server LLM')).to_have_count(0)
    responses['/v1/me']['scopes'] = ['server:admin']
    responses.update({'/v1/admin/stats': {}, '/v1/admin/server-policy': {'workspaceAgentEnabled': True},
                      '/v1/server-notice': '', '/v1/admin/llm': {'revision': '0', 'baseUrl': 'https://api.openai.com/v1'}})
    page.goto('https://orbits.test/admin/index.html?admin#/server/overview')
    panel = page.locator('section').filter(has=page.get_by_role('heading', name='Server LLM'))
    key = panel.get_by_label('API key', exact=True)
    expect(key).to_be_disabled()
    expect(panel).to_contain_text('ORBITS_LLM_ENCRYPTION_KEY')
    expect(panel).to_contain_text('If the model calls the search tool, a second request')
    responses['/v1/admin/llm']['encryptionReady'] = True
    page.reload()
    panel.get_by_label('Model ID').fill('demo')
    key.fill('browser-fixture')
    panel.get_by_label('Send workspace questions').check()
    save = panel.get_by_role('button', name='Save model settings')
    save.click()
    expect(panel).to_contain_text('External answers enabled')
    expect(panel.get_by_label('Use the external model')).not_to_be_checked()
    panel.get_by_label('Use the external model').check()
    save.click()
    expect(panel).to_contain_text('External summaries enabled')
    expect(panel).to_contain_text('Key saved')
    expect(key).to_have_value('')
    panel.get_by_label('Model base URL').fill('https://other.example/v1')
    save.click()
    expect(page.get_by_role('alert')).to_contain_text('Replace or clear the API key')
    panel.get_by_label('Delete saved API key').check()
    expect(key).to_be_disabled()
    with page.expect_request(lambda r: r.method == 'PUT') as request:
        save.click()
    assert request.value.post_data_json['clearKey'] and not request.value.post_data_json['enabled']
    assert not request.value.post_data_json['answersEnabled']
    expect(panel).to_contain_text('Local search and highlights')
    expect(panel).not_to_contain_text('Key saved')
    assert panel.evaluate('el => el.scrollWidth <= el.clientWidth')
    browser.close()
