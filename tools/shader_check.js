// Checks that the live viewfinder (GLSL) and the saved photo (Kotlin) come out the same.
//   gradle :engine:test --tests '*FilmTest*' -Pphoto=/a.jpg -Pshots=/tmp/out && node tools/shader_check.js /tmp/out
const { chromium } = require('playwright'), fs = require('fs'), path = require('path');
const dir = process.argv[2], assets = path.join(__dirname, '../app/src/main/assets');
const frag = n => '#version 300 es\n#define SOURCE sampler2D\n' + fs.readFileSync(path.join(assets, n), 'utf8');
const png = n => 'data:image/png;base64,' + fs.readFileSync(path.join(dir, n)).toString('base64');

(async () => {
  const browser = await chromium.launch({ args: ['--use-gl=angle', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
  const page = await browser.newPage();
  let bad = 0;
  for (const f of fs.readdirSync(dir).filter(f => f.endsWith('.lut'))) {
    const name = f.slice(0, -4);
    const r = await page.evaluate(async a => {
      const load = async src => { const i = new Image(); i.src = src; await i.decode(); return i; };
      const input = await load(a.input), want = await load(a.want), w = input.width, h = input.height;
      const gl = Object.assign(document.createElement('canvas'), { width: w, height: h }).getContext('webgl2', { preserveDrawingBuffer: true });
      const vs = '#version 300 es\nout vec2 vUv;\nvoid main() { vUv = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2); gl_Position = vec4(vUv * 2.0 - 1.0, 0.0, 1.0); }';
      const program = fs => {
        const p = gl.createProgram();
        for (const [t, s] of [[gl.VERTEX_SHADER, vs], [gl.FRAGMENT_SHADER, fs]]) {
          const o = gl.createShader(t); gl.shaderSource(o, s); gl.compileShader(o);
          if (!gl.getShaderParameter(o, gl.COMPILE_STATUS)) throw Error(gl.getShaderInfoLog(o));
          gl.attachShader(p, o);
        }
        gl.linkProgram(p); if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw Error(gl.getProgramInfoLog(p));
        return p;
      };
      const tex = target => {
        const t = gl.createTexture(); gl.bindTexture(target, t);
        for (const k of [gl.TEXTURE_MIN_FILTER, gl.TEXTURE_MAG_FILTER]) gl.texParameteri(target, k, gl.LINEAR);
        for (const k of [gl.TEXTURE_WRAP_S, gl.TEXTURE_WRAP_T, gl.TEXTURE_WRAP_R]) gl.texParameteri(target, k, gl.CLAMP_TO_EDGE);
        return t;
      };
      const src = tex(gl.TEXTURE_2D); gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, gl.RGBA, gl.UNSIGNED_BYTE, input);
      const lut = tex(gl.TEXTURE_3D); gl.texImage3D(gl.TEXTURE_3D, 0, gl.RGBA8, 33, 33, 33, 0, gl.RGBA, gl.UNSIGNED_BYTE, new Uint8Array(a.lut));
      const gw = Math.trunc(128 * w / Math.max(w, h)), gh = Math.trunc(128 * h / Math.max(w, h));
      const small = [0, 1].map(() => {
        const t = tex(gl.TEXTURE_2D); gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, gw, gh, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
        const b = gl.createFramebuffer(); gl.bindFramebuffer(gl.FRAMEBUFFER, b); gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, t, 0);
        return { t, b };
      });
      const I = [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1];
      const run = (p, buffer, vw, vh, set) => {
        gl.bindFramebuffer(gl.FRAMEBUFFER, buffer); gl.viewport(0, 0, vw, vh); gl.useProgram(p);
        set(n => gl.getUniformLocation(p, n)); gl.drawArrays(gl.TRIANGLES, 0, 3);
      };
      const use = (u, unit, target, t) => { gl.activeTexture(gl.TEXTURE0 + unit); gl.bindTexture(target, t); gl.uniform1i(u, unit); };
      const bright = program(a.bright), blur = program(a.blur), film = program(a.film);
      run(bright, small[0].b, gw, gh, u => { use(u('uSource'), 0, gl.TEXTURE_2D, src); gl.uniformMatrix4fv(u('uTransform'), false, I); gl.uniform2f(u('uCell'), 1 / gw, 1 / gh); });
      for (const pass of [0, 1]) run(blur, small[1 - pass].b, gw, gh, u => {
        use(u('uSource'), 0, gl.TEXTURE_2D, small[pass].t); gl.uniform1fv(u('uKernel'), a.set.uKernel); gl.uniform2f(u('uStep'), pass ? 0 : 1 / gw, pass ? 1 / gh : 0);
      });
      run(film, null, w, h, u => {
        use(u('uSource'), 0, gl.TEXTURE_2D, src); use(u('uGlowMap'), 1, gl.TEXTURE_2D, small[0].t); use(u('uLut'), 2, gl.TEXTURE_3D, lut);
        gl.uniformMatrix4fv(u('uTransform'), false, I); gl.uniform3fv(u('uGlow'), a.set.uGlow); gl.uniform1f(u('uGrain'), a.set.uGrain[0]);
        gl.uniform1f(u('uFringe'), a.set.uFringe[0]); gl.uniform2f(u('uSize'), w, h); gl.uniform1i(u('uSeed'), 3);
      });
      const got = new Uint8Array(w * h * 4); gl.readPixels(0, 0, w, h, gl.RGBA, gl.UNSIGNED_BYTE, got);
      const c = Object.assign(document.createElement('canvas'), { width: w, height: h }).getContext('2d'); c.drawImage(want, 0, 0);
      const ref = c.getImageData(0, 0, w, h).data; let sum = 0, off = 0;
      for (let i = 0; i < got.length; i++) if (i % 4 < 3) { const d = Math.abs(got[i] - ref[i]); sum += d; if (d > 12) off++; }
      gl.getExtension('WEBGL_lose_context').loseContext();
      return { mean: sum / (w * h * 3), off: off / (w * h * 3), error: gl.getError() };
    }, { input: png(name + '.in.png'), want: png(name + '.want.png'), lut: [...fs.readFileSync(path.join(dir, f))], set: JSON.parse(fs.readFileSync(path.join(dir, name + '.json'))), film: frag('film.frag'), bright: frag('bright.frag'), blur: frag('blur.frag') });
    const ok = r.mean < 2.5 && r.off < 0.03; if (!ok) bad++;
    console.log(`${ok ? 'ok ' : 'BAD'} ${name}: average difference ${r.mean.toFixed(2)} of 255, ${(100 * r.off).toFixed(2)}% of values off by more than 12`);
  }
  await browser.close(); process.exit(bad ? 1 : 0);
})();
