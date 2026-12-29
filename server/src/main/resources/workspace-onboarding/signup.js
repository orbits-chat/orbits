const $ = id => document.getElementById(id)
const q = new URLSearchParams(location.search)
const lang = (q.get('lang') || navigator.language).split('-')[0]
const copy = ({
  ko: ['계정 만들기', '표시 이름', '이메일', '비밀번호', '초대 코드 (선택)', '가입하기', '가입했습니다. 앱으로 돌아가 이메일로 로그인하세요.', '초대를 받았습니다.'],
  ja: ['アカウントを作成', '表示名', 'メール', 'パスワード', '招待コード（任意）', '登録', 'アプリに戻り、メールでログインしてください。', '招待されています。'],
  de: ['Konto erstellen', 'Anzeigename', 'E-Mail', 'Passwort', 'Einladungscode (optional)', 'Registrieren', 'Zurück in der App mit deiner E-Mail anmelden.', 'Du wurdest eingeladen.'],
})[lang] || ['Create an account', 'Display name', 'Email', 'Password', 'Invite code (optional)', 'Sign up', 'Account created. Return to the app and sign in with your email.', 'You have been invited.']
document.documentElement.lang = ['ko','ja','de'].includes(lang) ? lang : 'en'
$('host').textContent = location.host; $('heading').textContent = copy[0]; $('submit').textContent = copy[5]
for (const [i, label] of [...document.querySelectorAll('label[for]')].entries()) label.textContent = copy[i+1]
$('invite-title').textContent = copy[4]
const [nameHelp, passwordHelp] = ({ko:['팀원에게 보이는 이름입니다.', '8자 이상 입력하세요.'], ja:['チームに表示される名前です。', '8文字以上で入力してください。'], de:['Diesen Namen sieht dein Team.', 'Verwende mindestens 8 Zeichen.']})[lang] || ['The name your teammates will see.', 'Use at least 8 characters.']
$('name-help').textContent = nameHelp; $('password-help').textContent = passwordHelp
$('invite').value = q.get('invite') || ''; if ($('invite').value) { $('invite-option').open = true; $('invited').hidden = false; $('invited').textContent = copy[7] }
const login = new URL('/', location.origin)
login.searchParams.set('signin', '1'); login.searchParams.set('lang', document.documentElement.lang)
for (const key of ['createWorkspace','invite']) if (q.has(key)) login.searchParams.set(key, q.get(key))
$('login').href = login.href; $('login').hidden = q.get('native') === '1'
$('login').textContent = ({ko:'이미 계정이 있나요? 로그인', ja:'登録済みの方はログイン', de:'Schon registriert? Anmelden'})[lang] || 'Already registered? Sign in'
if (['https://web.orbits-chat.team', 'https://api.orbits-chat.team', 'https://orbits-app.startupme.me'].includes(location.origin)) {
  $('legal').textContent = ({ko:'이용약관 및 개인정보처리방침', ja:'利用規約とプライバシーポリシー（韓国語）', de:'Nutzungsbedingungen und Datenschutz (Koreanisch)'})[lang] || $('legal').textContent
  const [terms, policy, accept] = ({
    ko: ['서비스 이용약관', '콘텐츠 운영정책', '[필수] 서비스 이용약관과 콘텐츠 운영정책에 동의합니다.'],
    ja: ['利用規約（韓国語）', 'コンテンツ運営方針（韓国語）', '利用規約とコンテンツ運営方針に同意します（必須）。'],
    de: ['Nutzungsbedingungen (Koreanisch)', 'Inhaltsrichtlinie (Koreanisch)', 'Ich stimme den Nutzungsbedingungen und der Inhaltsrichtlinie zu (erforderlich).'],
  })[lang] || ['Terms of service (Korean)', 'Content policy (Korean)', 'I agree to the terms of service and content policy (required).']
  $('terms').textContent = terms; $('policy').textContent = policy; $('accept-label').textContent = accept
  $('accept').required = true; $('agreement').hidden = false
  $('legal').hidden = false
}
$('signup').onsubmit = async e => {
  e.preventDefault(); if ($('submit').disabled) return
  $('submit').disabled = true; $('message').textContent = ''
  try {
    const result = await fetch('/v1/auth/signup', {method:'POST', redirect:'error', headers:{'Content-Type':'application/json',Accept:'application/json'}, body:JSON.stringify({
      acceptedAgreement: $('accept').required && $('accept').checked ? 'terms:v1,acceptable-use:v1' : undefined,
      displayName:$('name').value.trim(),email:$('email').value.trim(),password:$('password').value,inviteCode:$('invite').value.trim(),locale:document.documentElement.lang,deviceName:'Orbits web signup'})})
    const data = await result.json(); if (!result.ok) throw Error(data.message || `HTTP ${result.status}`)
    $('signup').reset(); $('signup').hidden = true
    if (q.get('native') === '1') {
      $('message').textContent = copy[6]
      await fetch('/v1/auth/logout', {method:'POST',redirect:'error',headers:{Authorization:`Bearer ${data.token}`}})
    } else {
      localStorage.setItem('deviceId',data.deviceId); localStorage.setItem('token',data.token)
      location.replace(q.get('createWorkspace') === '1' ? '/onboarding/workspace/?lang='+document.documentElement.lang : '/?lang='+document.documentElement.lang)
    }
  } catch (err) { $('message').textContent = err.message } finally { $('submit').disabled = false }
}
