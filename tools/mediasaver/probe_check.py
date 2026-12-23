import asyncio
import os
import shutil
from pathlib import Path
from playwright.async_api import async_playwright

SCRIPT = Path('mobile/android/fenix/app/src/main/assets/extensions/mediasaver/observe.js').read_text()

async def check(page, html, count):
    await page.route('https://fixture.test/**', lambda route: route.fulfill(status=200, body=html, content_type='text/html'))
    await page.goto('https://fixture.test/lesson')
    await page.evaluate('''() => {
      window.captured=[];
      window.browser={runtime:{sendNativeMessage:async (_,m)=>{
        if(m.hello)return 'nonce'; window.captured.push(m); return true;
      }}};
    }''')
    await page.add_script_tag(content=SCRIPT)
    await page.wait_for_function('window.captured.length>0', timeout=5000)
    actual=await page.evaluate('window.captured.at(-1).items')
    assert len(actual)==count, f'expected {count}, got {actual}'
    return actual

async def main():
  async with async_playwright() as p:
    executable=os.getenv('CHROME_BIN') or shutil.which('google-chrome') or shutil.which('chromium')
    browser=await p.chromium.launch(executable_path=executable, args=['--no-sandbox'], headless=True)
    page=await browser.new_page(viewport={'width':900,'height':700})
    video=lambda title,path:f'<video title="{title}" controls width="500" height="300" src="https://fixture.test/media/{path}.mp4"></video>'
    cases=[('A ad only','<main><div data-ad>'+video('Ad','ad')+'</div></main>',0),
           ('B one main','<main>'+video('Lecture','lecture')+'</main>',1),
           ('C two main','<main>'+video('Lecture','lecture')+video('Clip','clip')+'</main>',2),
           ('One item two qualities','<main><video title="Lecture" controls width="500" height="300"><source src="https://fixture.test/media/lecture-360.mp4" label="360p"><source src="https://fixture.test/media/lecture-720.mp4" label="720p"></video></main>',1),
           ('Duplicate sighting','<main>'+video('Lecture','lecture')+video('Lecture','lecture')+'</main>',1),
           ('Unmarked outside main',video('Unknown','unknown'),0)]
    failed=0
    for name,html,count in cases:
      try:
        result=await check(page,html,count)
        print(name,'PASS',len(result))
      except Exception as e:
        failed+=1
        print(name,'FAIL',str(e)[:350])
    signed='<main><video controls width="500" height="300" src="https://fixture.test/media/lesson.mp4?signature=fixture-secret"></video></main>'
    try:
      result=await check(page,signed,1)
      assert result[0]['formats'][0]['url'].endswith('?signature=fixture-secret')
      print('Signed URL intact PASS 1')
    except Exception as e:
      failed+=1
      print('Signed URL intact FAIL',str(e)[:120])
    await browser.close()
    assert failed==0, f'{failed} fixture cases failed'

asyncio.run(main())
