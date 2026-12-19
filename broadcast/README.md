# OBS rehearsal (KDE Wayland + PipeWire)

Run from the repository root. Requires PipeWire-Pulse, `pactl`, `paplay` and the freedesktop sound theme.

1. `bash broadcast/audio.sh up` creates a temporary stereo 48 kHz output. Run before opening OBS and Discord, and again after a PipeWire restart or login.
2. In OBS, set **Settings → Audio → Sample Rate** to 48 kHz. Disable global Desktop Audio and add **Audio Output Capture (PulseAudio)** for **Seoah_OBS**. This captures `seoah_obs.monitor`; don't add it twice. Add your mic separately.
3. Start a local recording and run `bash broadcast/audio.sh test`. Only the Seoah meter should move. Play back the recording to verify. For live monitoring, set OBS's monitoring device to physical headphones, then choose **Monitor and Output** for this source in Advanced Audio Properties. Never monitor back into Seoah_OBS.
4. Configure direct playback below. Keep Discord on headphones, **not** Seoah_OBS. Capture guests separately if needed.
5. Start Warudo and load `hansam1` (see [avatar setup](../avatar/PLAN.md)). Add **Window Capture (PipeWire)** in OBS, or **Screen Capture (PipeWire)** and choose the Warudo window in KDE's portal. Don't share the entire desktop. Leave the window unminimized. For an overlay, use a solid background and OBS Chroma Key if needed.
6. Record a spoken reply. Check lip sync in the recording: avatar events follow the local PCM writes, not the OBS recording clock, so if the mouth moves early, add **Render Delay** to the Warudo source. If audio leads, use a positive audio sync offset instead.

After recording, stop the bot before `bash broadcast/audio.sh down`.

## 치지직 실시간 채팅 (선택)

1. [치지직 개발자 센터](https://developers.chzzk.naver.com/)에서 애플리케이션에 **채팅 메시지 조회** 권한을 추가하고 로그인 리디렉션 URL을 `http://127.0.0.1:18941/callback`으로 등록한다.
2. 방송 PC에서 저장소 루트로 이동해 `uv run broadcast/chzzk.py login` 실행. Client ID와 Secret을 터미널에 입력하고 **방송할 계정**으로 브라우저에서 동의한다. 인증 정보는 `~/.config/seoah/chzzk.json`(0600)에 평문으로 저장되며 갱신 시 교체된다. 공유하거나 커밋하지 않는다. 재인증 시 먼저 코어를 종료한다.
3. 아래 Direct TTS 설정을 완료하고 `config.toml`의 `[chzzk]`에서 `enabled = true`로 변경한다. `batchMs = 3000`, `maxMessages = 20`이 기본값이다. `[broadcast].channelId`는 그대로 디스코드 채널 ID다. 치지직은 OAuth로 인증한 채널만 구독한다.
4. `bash broadcast/audio.sh up` 후 `cd core && ./gradlew run`. `uv`가 코어의 PATH에 있어야 한다. `[CHZZK] CHAT subscribed`를 확인하고 **다른 계정**으로 채팅을 보내 OBS 로컬 녹화로 확인한다. 스트리머 본인의 메시지는 무시한다.

시청자 채팅의 닉네임과 본문이 Gemini로 전달된다. 서아가 말하는 동안에는 최근 채팅만 보관한다. 치지직과 방송용 디스코드 채널은 오목을 포함한 대화 기록을 공유한다. 답변은 디스코드 채널에도 기록되므로 민감한 운영 정보를 이 채널에 올리지 않는다. 디스코드 방송 채널의 `[seoah off]` / `[seoah on]`으로 반응을 일시 중지하거나 재개할 수 있다. 이미 재생 중인 문장을 즉시 끊으려면 OBS에서 해당 소스를 음소거한다. 공개 방송 전에 별도 모더레이션을 준비한다. 후원 수신과 채팅 전송은 포함하지 않는다.

[공식 인증 문서](https://chzzk.gitbook.io/chzzk/chzzk-api/authorization) · [세션 및 이벤트](https://chzzk.gitbook.io/chzzk/chzzk-api/session)

## 자율 진행 리허설

방송 채널에서 **채널 관리** 권한이 있는 운영자가 `[seoah auto start]`로 시작한다. `[seoah auto status]`로 확인하고 `[seoah auto stop]`으로 자율 발화만 중지한다. `[seoah off]`도 자율 진행을 해제한다. `[seoah on]`이나 프로세스 재시작만으로 자동으로 시작하지 않는다. OBS 송출을 직접 시작하거나 라이브 여부를 감지하지는 않는다.

```toml
[director]
idleSeconds = 20
maxTurns = 9
topics = ["게임할 때 나오는 버릇", "오목에서 한 수 무르기", "야식 취향"]
```

마지막 문장 재생이 끝난 뒤 조용할 때만 작동한다. 한 주제에 도입 → 구체적인 이야기 → 시청자 질문 순으로 세 번 진행하고 다음 주제로 넘어간다. 한 번에 최대 두 문장이다. 시청자 채팅과 디스코드 입력, 오목 이벤트가 우선이다. 진행 지시는 기록하지 않고 자율 발화에서는 게임 도구를 호출하지 않는다. 중단된 생성 요청도 `maxTurns`에 포함되며 한도 도달 시 다시 시작 명령이 필요하다. 일반 채팅 응답은 이 한도와 무관하다.

먼저 OBS 로컬 녹화로 테스트한다. 시작 후 첫 발화가 끝나기 전에 채팅을 보내 다음 문장 대신 채팅에 반응하는지 확인한다. 이미 재생을 시작한 문장은 끝까지 말한다. 즉시 차단하려면 OBS 소스를 음소거한다. `mirrorDiscord = true`이면 연결된 음성 채널에도 들리므로 별도로 확인한다.

## Direct TTS playback

Install `pacat` (Fedora: `pulseaudio-utils`). With CosyVoice configured, add this to the root `config.toml`, replacing the example ID with a private Discord channel ID:

```toml
[broadcast]
enabled = true
channelId = 123456789012345678
sink = "seoah_obs"
mirrorDiscord = false
```

Set `avatarCommand = ["voice-trainer/.venv/bin/python", "-u", "-B", "avatar/live.py"]` under the existing `[discord]` section. Run `cd core && ./gradlew run` and wait for `Avatar ready` in the bot log. The bot starts and stops the bridge; don't launch a separate copy. Select the same channel with `[seoah avatar]` unless already selected via `discord.avatarChannelId`. Send a message: Seoah should speak locally and post text without a WAV. Only the configured channel feeds the sink; changing the avatar selection doesn't change the audio route.

No voice call is needed for text input. For spoken input use the voice channel's own ID and `[seoah join]`. With `mirrorDiscord = false` guests will not hear Seoah in Discord. Set it to `true` to also send the same PCM to the joined call. Don't mix that copy back into OBS. If local playback fails, check the bot log; the reply falls back to text. Mute the source in OBS to cut it immediately; leaving Discord voice does not stop local output.
