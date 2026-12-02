package com.smartcam.gl

object Shaders {
    const val VS = """#version 300 es
layout(location=0) in vec2 aPos;
out vec2 vUv;
void main(){ vUv = aPos*0.5+0.5; gl_Position = vec4(aPos,0.0,1.0); }
"""

    /** Pass 0: camera OES -> khung ra (xoay khoá ngang + bù rung + zoom vừa khít). */
    const val SCENE = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uCam;
uniform mat4 uSTM;
uniform vec2 uUnit;      // kích thước khung ra theo pixel nguồn (đã nhân K)
uniform mat2 uRot;       // R(psi + delta)
uniform vec2 uTrans;     // bù tịnh tiến (pixel nguồn, hệ A)
uniform float uMirror;   // -1 camera trước
uniform mat2 uRawFromA;  // R(-sensorOrientation)
uniform vec2 uRaw;
in vec2 vUv; out vec4 fc;
void main(){
  vec2 o = vec2(vUv.x, 1.0 - vUv.y);
  vec2 p = uRot * ((o - 0.5) * uUnit) + uTrans;
  vec2 pu = vec2(p.x * uMirror, p.y);
  vec2 r = uRawFromA * pu;
  vec2 uv = r / uRaw + 0.5;
  vec4 t = uSTM * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0);
  fc = vec4(texture(uCam, t.xy).rgb, 1.0);
}
"""

    /** Pass 1: bản đồ truyền xạ (dark channel prior) ở độ phân giải thấp. */
    const val TRANS = """#version 300 es
precision highp float;
uniform sampler2D uScene; uniform vec3 uA; uniform float uOmega; uniform float uSpacing;
in vec2 vUv; out vec4 fc;
void main(){
  float dmin = 1.0;
  for(int j=-2;j<=2;j++) for(int i=-2;i<=2;i++){
    vec3 s = texture(uScene, vUv + vec2(float(i),float(j))*uSpacing).rgb / uA;
    dmin = min(dmin, min(s.r, min(s.g, s.b)));
  }
  fc = vec4(1.0 - uOmega*dmin, 0.0, 0.0, 1.0);
}
"""

    /** Pass 2: dehaze + log + hoà trộn với khung đóng băng khi chuyển camera. */
    const val FINAL = """#version 300 es
precision highp float;
uniform sampler2D uScene; uniform sampler2D uT; uniform sampler2D uFreeze;
uniform float uDehaze; uniform vec3 uA; uniform float uT0; uniform vec2 uTT;
uniform float uFade; uniform int uLog;
in vec2 vUv; out vec4 fc;
vec3 srgb2lin(vec3 c){ return mix(c/12.92, pow((c+0.055)/1.055, vec3(2.4)), step(0.04045, c)); }
vec3 logEnc(vec3 c){
  vec3 x = max(srgb2lin(c), vec3(0.0));
  if(uLog==1) return log(1.0+64.0*x)/log(65.0);
  if(uLog==2){
    vec3 hi = (420.0 + log((x+0.01)/0.19)/2.302585*261.5)/1023.0;
    vec3 lo = (x*(171.2102946929-95.0)/0.01125 + 95.0)/1023.0;
    return mix(lo, hi, step(0.01125, x));
  }
  if(uLog==3){
    vec3 hi = 0.24719*log(5.555556*x+0.052272)/2.302585 + 0.385537;
    vec3 lo = 5.367655*x + 0.092809;
    return mix(lo, hi, step(0.010591, x));
  }
  return c;
}
void main(){
  vec3 col = texture(uScene, vUv).rgb;
  if(uDehaze > 0.5){
    float t = 0.0;
    for(int j=-1;j<=1;j++) for(int i=-1;i<=1;i++) t += texture(uT, vUv + vec2(float(i),float(j))*uTT).r;
    t = max(t/9.0, uT0);
    col = clamp((col - uA)/t + uA, 0.0, 1.0);
  }
  if(uLog > 0) col = logEnc(col);
  if(uFade < 1.0){
    vec3 f = textureLod(uFreeze, vUv, 3.0).rgb;
    col = mix(f, col, uFade);
  }
  fc = vec4(col, 1.0);
}
"""
}
