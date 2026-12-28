const $ = id => document.getElementById(id)
const params = new URLSearchParams(location.search)
const embedded = params.get('embedded') === '1'
let grant = embedded ? location.hash.slice(1) : ''
if (location.hash) history.replaceState(null, '', location.pathname + location.search)
const token = embedded ? null : localStorage.getItem('token')
const language = (params.get('lang') || (!embedded && localStorage.getItem('locale')) || navigator.language).split('-')[0]
const translations = {
  ko: {
    title: '워크스페이스 만들기', basicsStep: '기본 정보', visibilityStep: '공개 범위', invitesStep: '초대', basicsTitle: '워크스페이스 이름을 정하세요',
    customizeStep: '꾸미기', customizeTitle: '첫 워크스페이스 꾸미기', channels: '초기 채널 (선택)',
    channelHelp: '한 줄에 하나씩 최대 10개까지 입력하세요. 새 멤버는 이 공개 채널에 자동으로 참여하고 이전 메시지도 볼 수 있어요. 기본 참여 채널은 관리 콘솔에서 변경할 수 있어요.',
    invalidChannels: '채널 이름은 중복 없이 1~80자로, 최대 10개까지 입력하세요.',
    name: '워크스페이스 이름', description: '워크스페이스 소개 (선택)', descriptionLength: '소개는 500바이트 이하로 입력하세요.', photo: '워크스페이스 사진 (선택)', photoHelp: '10MB 미만의 JPEG, PNG, WebP를 선택하세요.', removePhoto: '사진 제거',
    visibilityTitle: '누가 이 워크스페이스를 찾을 수 있나요?', private: '비공개', privateHelp: '워크스페이스 탐색 목록에 나오지 않으며, 초대로만 참여할 수 있습니다.',
    listed: '공개 — 이 서버에서만', listedHelp: '이 서버에 로그인한 사용자가 탐색 목록에서 찾을 수 있습니다.', open: '로그인한 사용자가 초대 없이 참여할 수 있게 허용',
    visibilityHelp: '다른 사람에게 무엇이 보이나요?',
    directoryHelp: '공개하면 이 서버에 로그인한 사용자에게 워크스페이스 이름·소개·사진이 보입니다. 인터넷 전체에 공개되는 것은 아닙니다.',
    joiningHelp: '멤버 목록·채널·메시지는 탐색 목록에 표시되지 않습니다. 공개 워크스페이스도 초대 없이 참여하는 옵션을 켜지 않으면 초대가 필요합니다.',
    invitesTitle: '첫 팀원을 초대하세요', emails: '이메일 주소 (선택)', emailHelp: '쉼표 또는 줄바꿈으로 구분해 최대 20개를 입력하세요. 비워 두고 나중에 초대해도 됩니다.',
    back: '뒤로', next: '다음', create: '워크스페이스 만들기', signIn: 'Orbits에 로그인',
    expired: '생성 화면이 만료되었습니다. 앱에서 워크스페이스 만들기를 다시 열어 주세요.', signInAgain: '세션이 만료되었습니다. 다시 로그인하세요.',
    invalidEmail: '이메일 주소를 확인하세요. 최대 20개까지 입력할 수 있습니다.', invalidPhoto: '10MB 미만의 JPEG, PNG, WebP 이미지를 선택하세요.', failed: '워크스페이스를 만들지 못했습니다. 다시 시도하세요.',
  },
  ja: {
    title: 'ワークスペースを作成', basicsStep: '基本情報', visibilityStep: '公開範囲', invitesStep: '招待', basicsTitle: 'ワークスペースの名前を決める',
    customizeStep: '設定', customizeTitle: '最初のワークスペースをカスタマイズ', channels: '最初のチャンネル（任意）',
    channelHelp: '1行に1つ、最大10個まで入力できます。新しいメンバーはこれらの公開チャンネルに自動参加し、過去のメッセージも読めます。既定の参加先は管理画面で変更できます。',
    invalidChannels: '重複しない1〜80文字のチャンネル名を最大10個まで入力してください。',
    name: 'ワークスペース名', description: '説明（任意）', descriptionLength: '説明は 500 バイト以内で入力してください。', photo: 'ワークスペースの画像（任意）', photoHelp: '10 MB 未満の JPEG、PNG、WebP を選んでください。', removePhoto: '画像を削除',
    visibilityTitle: '誰がワークスペースを見つけられますか？', private: '非公開', privateHelp: 'ワークスペースの一覧には表示されず、参加には招待が必要です。',
    listed: '公開（このサーバー内のみ）', listedHelp: 'このサーバーにログインしたユーザーが一覧で見つけられます。', open: 'ログインしたユーザーは招待なしで参加できる',
    visibilityHelp: '他のユーザーには何が見えますか？',
    directoryHelp: '公開すると、このサーバーにログインしたユーザーに名前、説明、画像が表示されます。インターネット全体に公開されるわけではありません。',
    joiningHelp: 'メンバー一覧、チャンネル、メッセージはワークスペースの一覧には表示されません。公開でも、招待なしの参加を許可しない限り、参加には招待が必要です。',
    invitesTitle: '最初のメンバーを招待', emails: 'メールアドレス（任意）', emailHelp: '最大 20 件をカンマか改行で区切って入力します。後から招待することもできます。',
    back: '戻る', next: '次へ', create: 'ワークスペースを作成', signIn: 'Orbits にログイン',
    expired: '作成画面の有効期限が切れました。アプリから作成画面を開き直してください。', signInAgain: 'セッションの有効期限が切れました。ログインし直してください。',
    invalidEmail: 'メールアドレスを確認してください。最大 20 件まで入力できます。', invalidPhoto: '10 MB 未満の JPEG、PNG、WebP を選んでください。', failed: '作成できませんでした。もう一度お試しください。',
  },
  de: {
    title: 'Arbeitsbereich erstellen', basicsStep: 'Grundlagen', visibilityStep: 'Sichtbarkeit', invitesStep: 'Einladungen', basicsTitle: 'Gib deinem Arbeitsbereich einen Namen',
    customizeStep: 'Gestaltung', customizeTitle: 'Gestalte deinen ersten Arbeitsbereich', channels: 'Erste Kanäle (optional)',
    channelHelp: 'Bis zu 10 Namen, einer pro Zeile. Neue Mitglieder treten diesen öffentlichen Kanälen automatisch bei und können den Verlauf lesen. Die Standardkanäle lassen sich in der Verwaltung ändern.',
    invalidChannels: 'Gib bis zu 10 unterschiedliche Kanalnamen mit je 1–80 Zeichen ein.',
    name: 'Name des Arbeitsbereichs', description: 'Beschreibung (optional)', descriptionLength: 'Die Beschreibung darf höchstens 500 Byte lang sein.', photo: 'Bild des Arbeitsbereichs (optional)', photoHelp: 'Wähle ein JPEG, PNG oder WebP unter 10 MB.', removePhoto: 'Bild entfernen',
    visibilityTitle: 'Wer kann den Arbeitsbereich finden?', private: 'Privat', privateHelp: 'Nicht im Verzeichnis sichtbar. Der Beitritt ist nur mit einer Einladung möglich.',
    listed: 'Öffentlich auf diesem Server', listedHelp: 'Personen, die auf diesem Server angemeldet sind, können ihn im Verzeichnis finden.', open: 'Angemeldete Personen dürfen ohne Einladung beitreten',
    visibilityHelp: 'Was können andere sehen?',
    directoryHelp: 'Angemeldete Personen auf diesem Server sehen den Namen, die Beschreibung und das Bild. Im offenen Internet ist der Arbeitsbereich nicht sichtbar.',
    joiningHelp: 'Die Mitgliederliste, Kanäle und Nachrichten stehen nicht im Verzeichnis. Auch bei einem öffentlichen Arbeitsbereich ist eine Einladung nötig, außer du erlaubst den Beitritt ohne Einladung.',
    invitesTitle: 'Lade die ersten Teammitglieder ein', emails: 'E-Mail-Adressen (optional)', emailHelp: 'Bis zu 20 Adressen, getrennt durch Kommas oder Zeilenumbrüche. Du kannst auch später einladen.',
    back: 'Zurück', next: 'Weiter', create: 'Arbeitsbereich erstellen', signIn: 'Bei Orbits anmelden',
    expired: 'Die Sitzung ist abgelaufen. Öffne die Einrichtung in der App erneut.', signInAgain: 'Die Sitzung ist abgelaufen. Melde dich erneut an.',
    invalidEmail: 'Prüfe die E-Mail-Adressen. Bis zu 20 Adressen sind möglich.', invalidPhoto: 'Wähle ein JPEG, PNG oder WebP unter 10 MB.', failed: 'Der Arbeitsbereich konnte nicht erstellt werden. Versuche es erneut.',
  },
}
const copy = {
  invalidChannels: 'Enter up to 10 unique channel names of 1–80 characters each.',
  next: 'Continue', create: 'Create workspace', descriptionLength: 'Use up to 500 bytes for the description.', expired: 'Setup expired. Open Create workspace again in the app.', signInAgain: 'Your session expired. Sign in again.',
  invalidEmail: 'Check the email addresses. You can add up to 20.', invalidPhoto: 'Choose a JPEG, PNG or WebP image under 10 MB.', failed: 'Could not create the workspace. Try again.',
  ...translations[language],
}
if (translations[language]) {
  document.documentElement.lang = language
  document.title = `${copy.title} · Orbits`
  document.querySelectorAll('[data-copy]').forEach(el => { el.textContent = copy[el.dataset.copy] })
}

const form = $('onboarding')
const steps = Array.from(form.querySelectorAll('fieldset'))
const progress = Array.from($('progress').children)
const button = $('continue')
const path = '/onboarding/workspace/'
const validGrant = value => /^[A-Za-z0-9_-]{43}$/.test(value)
let step = 0
let busy = false
let avatarJpeg = ''
$('server').textContent = location.host
if (embedded) $('home').removeAttribute('href')

function error(message) {
  $('error').textContent = message
  $('error').hidden = !message
}
function show(index) {
  step = index
  steps.forEach((el, i) => { el.hidden = el.disabled = i !== index })
  progress.forEach((el, i) => { if (i === index) el.setAttribute('aria-current', 'step'); else el.removeAttribute('aria-current') })
  $('back').hidden = index === 0
  button.textContent = index === steps.length - 1 ? copy.create : copy.next
  const legend = steps[index].querySelector('legend')
  legend.tabIndex = -1
  legend.focus()
}
function setBusy(value) {
  busy = value
  for (const id of ['continue', 'back', 'photo', 'remove-photo']) $(id).disabled = value
}
$('back').onclick = () => { error(''); show(step - 1) }
$('name').oninput = () => {
  $('name').setCustomValidity('')
  $('initials').textContent = [...$('name').value.trim()].slice(0, 2).join('').toUpperCase() || 'O'
}
const channelNames = () => $('channels').value.split('\n').map(line => line.trim()).filter(Boolean)
$('channels').oninput = () => {
  const names = channelNames().slice(0, 10)
  $('channel-preview').replaceChildren(...names.map(name => {
    const tag = document.createElement('span')
    tag.textContent = '#' + name.replace(/^#/, '').trim()
    return tag
  }))
}
form.onchange = event => {
  if (event.target.name !== 'visibility') return
  const listed = event.target.value === 'listed'
  $('open-join').hidden = $('open').disabled = !listed
  if (!listed) $('open').checked = false
}
function updatePhoto(value = '') {
  avatarJpeg = value
  $('photo-preview').hidden = $('remove-photo').hidden = !value
  $('initials').hidden = Boolean(value)
  if (value) $('photo-preview').src = `data:image/jpeg;base64,${value}`
  else $('photo-preview').removeAttribute('src')
}
$('remove-photo').onclick = () => { $('photo').value = ''; updatePhoto(); error('') }
$('photo').onchange = async () => {
  const file = $('photo').files[0]
  if (!file) return
  error(''); setBusy(true)
  let url
  try {
    if (file.size >= 10 * 1024 * 1024 || !/^image\/(jpeg|png|webp)$/.test(file.type)) throw Error()
    const image = new Image()
    url = URL.createObjectURL(file)
    image.src = url
    await image.decode()
    const size = Math.min(image.naturalWidth, image.naturalHeight)
    const canvas = document.createElement('canvas')
    canvas.width = canvas.height = 96
    const ctx = canvas.getContext('2d')
    ctx.fillStyle = '#fff'; ctx.fillRect(0, 0, 96, 96)
    ctx.drawImage(image, (image.naturalWidth - size) / 2, (image.naturalHeight - size) / 2, size, size, 0, 0, 96, 96)
    const jpeg = canvas.toDataURL('image/jpeg', .8).split(',')[1]
    if (!jpeg || atob(jpeg).length > 16 * 1024) throw Error()
    updatePhoto(jpeg)
  } catch { $('photo').value = ''; error(copy.invalidPhoto) }
  finally { if (url) URL.revokeObjectURL(url); setBusy(false) }
}

async function post(endpoint, bearer, value) {
  const response = await fetch(`/v1/workspace-onboarding/${endpoint}`, {
    method: 'POST', redirect: 'error', cache: 'no-store',
    headers: { Authorization: `Bearer ${bearer}`, Accept: 'application/json', 'Content-Type': 'application/json' },
    body: JSON.stringify(value),
  })
  if (response.status === 401) {
    if (embedded) throw Error(copy.expired)
    if (endpoint === 'grant') { $('sign-in').hidden = false; throw Error(copy.signInAgain) }
    throw Error(copy.failed)
  }
  if (response.status === 429 && endpoint === 'email-send') throw Error(({ko:'최근 받은 번호를 입력하거나 잠시 후 다시 요청하세요.', ja:'直近のコードを入力するか、しばらくしてから再送信してください。', de:'Nutze den letzten Code oder versuche es später erneut.'})[language] || 'Enter the last code you received or request another later.')
  const result = await response.json()
  if (!response.ok) throw Error(result.message || copy.failed)
  return result
}

form.onsubmit = async event => {
  event.preventDefault()
  if (busy) return
  error('')
  const name = $('name').value.trim()
  if (!name) { show(0); $('name').value = ''; $('name').reportValidity(); return }
  const description = $('description').value.trim()
  if (new TextEncoder().encode(description).length > 500) { show(0); error(copy.descriptionLength); $('description').focus(); return }
  const initialChannels = channelNames()
  const keys = initialChannels.map(name => name.replace(/^#/, '').trim().toLowerCase())
  if (step > 0 && (keys.length > 10 || keys.some(key => !key || key.length > 80) || new Set(keys).size !== keys.length)) {
    show(1); error(copy.invalidChannels); $('channels').focus(); return
  }
  if (step < steps.length - 1) { show(step + 1); return }
  const inviteEmails = [...new Set($('emails').value.trim().toLowerCase().split(/[,\s]+/).filter(Boolean))]
  if (inviteEmails.length > 20 || inviteEmails.some(email => email.length > 254 || !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email))) {
    error(copy.invalidEmail); $('emails').focus(); return
  }
  const listed = form.elements.visibility.value === 'listed'
  setBusy(true)
  try {
    if (!grant) grant = await post('grant', token, {})
    if (!validGrant(grant)) throw Error(copy.failed)
    const created = await post('complete', grant, { name, description, listed, openJoin: listed && $('open').checked, inviteEmails, avatarJpeg, initialChannels })
    if (typeof created.id !== 'string' || !/^[1-9]\d*$/.test(created.id)) throw Error(copy.failed)
    location.replace(embedded ? `${path}?created=${created.id}` : `/?workspace=${created.id}`)
    return
  } catch (e) { error(e instanceof TypeError ? copy.failed : e.message || copy.failed) }
  setBusy(false)
}

const verify = $('verify')
const [label, confirm, resend, sent, wrong, retry] = ({
  ko: ['이메일 인증번호', '인증하고 계속', '번호 다시 받기', '가입 이메일로 보낸 6자리 번호를 10분 안에 입력하세요.', '번호가 틀리거나 만료됐습니다.', '다시 시도'],
  ja: ['メール認証コード', '確認して続行', '再送信', 'メールの6桁のコードを10分以内に入力してください。', 'コードが違うか期限切れです。', '再試行'],
  de: ['E-Mail-Code', 'Bestätigen und weiter', 'Erneut senden', 'Gib den sechsstelligen Code innerhalb von zehn Minuten ein.', 'Code falsch oder abgelaufen.', 'Erneut versuchen'],
})[language] || ['Email verification code', 'Verify and continue', 'Resend code', 'Enter the six-digit code sent to your email within ten minutes.', 'Incorrect or expired code.', 'Retry']
$('code-label').textContent = label; $('confirm-code').textContent = confirm; $('send-code').textContent = resend; $('retry-start').textContent = retry
function resume() { verify.hidden = true; form.hidden = false; error(''); show(step) }
async function check(endpoint, value) {
  if (busy) return
  busy = true; $('send-code').disabled = $('confirm-code').disabled = true; error('')
  try {
    if (await post(endpoint, grant, value)) resume()
    else if (endpoint === 'email-send') $('code-help').textContent = sent
    else error(wrong)
  } catch (e) { error(e.message) }
  finally { busy = false; $('send-code').disabled = $('confirm-code').disabled = false }
}
$('send-code').onclick = () => check('email-send', {})
verify.onsubmit = e => { e.preventDefault(); void check('email-confirm', $('code').value) }
async function start() {
  $('retry-start').hidden = true; error('')
  try {
    if (!embedded) grant = await post('grant', token, {})
    if (!validGrant(grant)) throw Error(copy.expired)
    if (await post('email-status', grant, {})) return resume()
    verify.hidden = false; $('code').focus(); await check('email-send', {})
  } catch (e) { error(e.message); $('retry-start').hidden = false }
}
$('retry-start').onclick = start
if (!embedded && !token) location.replace('/?createWorkspace=1')
else void start()
