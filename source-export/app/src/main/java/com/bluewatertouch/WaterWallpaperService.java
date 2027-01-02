package com.bluewatertouch;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.wallpaper.WallpaperService;
import android.view.MotionEvent;
import android.view.SurfaceHolder;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/** Live wallpaper using a damped 2-D water-height simulation. */
public class WaterWallpaperService extends WallpaperService {
    @Override public Engine onCreateEngine() { return new WaterEngine(); }

    private class WaterEngine extends Engine implements SharedPreferences.OnSharedPreferenceChangeListener {
        private static final int GRID_W = 128;
        private static final int GRID_H = 256;
        
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final SharedPreferences prefs = getSharedPreferences("water_settings", MODE_PRIVATE);
        // Grid row zero is the top edge of the displayed photograph.
        private final float[] current = new float[GRID_W * GRID_H];
        private final float[] previous = new float[GRID_W * GRID_H];
        private final float[] next = new float[GRID_W * GRID_H];
        private final byte[] heightBytes = new byte[GRID_W * GRID_H];
        private ByteBuffer heightBuffer;
        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface surface = EGL14.EGL_NO_SURFACE;
        private int program, photoTexture, heightTexture;
        private int width = 1, height = 1;
        private boolean visible, ready;
        private FloatBuffer vertices;
        private ShortBuffer indices;
        private int indexCount;
        private volatile boolean textureReloadPending;
        private float lastX, lastY;
        private long lastFrameNanos;
        private final Runnable drawRunnable = new Runnable() {
            @Override public void run() {
                if (visible) {
                    drawFrame();
                    handler.postDelayed(this, 16);
                }
            }
        };

        WaterEngine() {
            setTouchEventsEnabled(true);
            prefs.registerOnSharedPreferenceChangeListener(this);
            final int columns = 96, rows = 160;
            float[] mesh = new float[(columns + 1) * (rows + 1) * 4];
            int v = 0;
            for (int y = 0; y <= rows; y++) {
                float fy = y / (float) rows;
                for (int x = 0; x <= columns; x++) {
                    float fx = x / (float) columns;
                    mesh[v++] = fx * 2f - 1f;
                    mesh[v++] = fy * 2f - 1f;
                    mesh[v++] = fx;
                    // Android bitmaps start with their first row at the top;
                    // OpenGL's v=0 is the bottom. Flip V exactly once here.
                    mesh[v++] = 1f - fy;
                }
            }
            ByteBuffer vb = ByteBuffer.allocateDirect(mesh.length * 4).order(ByteOrder.nativeOrder());
            vertices = vb.asFloatBuffer(); vertices.put(mesh).position(0);
            short[] ix = new short[rows * columns * 6];
            int k = 0;
            for (int y = 0; y < rows; y++) for (int x = 0; x < columns; x++) {
                int a = y * (columns + 1) + x, b = a + 1, c = a + columns + 1, d = c + 1;
                ix[k++] = (short)a; ix[k++] = (short)c; ix[k++] = (short)b;
                ix[k++] = (short)b; ix[k++] = (short)c; ix[k++] = (short)d;
            }
            indexCount = ix.length;
            ByteBuffer ib = ByteBuffer.allocateDirect(ix.length * 2).order(ByteOrder.nativeOrder());
            indices = ib.asShortBuffer(); indices.put(ix).position(0);
            heightBuffer = ByteBuffer.allocateDirect(GRID_W * GRID_H).order(ByteOrder.nativeOrder());
        }

        @Override public void onSurfaceChanged(SurfaceHolder holder, int format, int w, int h) {
            width = Math.max(1, w); height = Math.max(1, h);
            initEgl(holder);
            if (ready) { createPhotoTexture(); createHeightTexture(); }
            drawFrame();
        }

        @Override public void onVisibilityChanged(boolean isVisible) {
            visible = isVisible;
            handler.removeCallbacks(drawRunnable);
            if (visible) { lastFrameNanos = 0; handler.post(drawRunnable); }
        }

        @Override public void onDestroy() {
            visible = false; handler.removeCallbacks(drawRunnable);
            prefs.unregisterOnSharedPreferenceChangeListener(this);
            releaseEgl(); super.onDestroy();
        }

        @Override public void onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                int p = event.getActionIndex();
                lastX = event.getX(p); lastY = event.getY(p);
                addImpulse(lastX / width, lastY / height, 0.85f);
            } else if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() > 0) {
                float x = event.getX(0), y = event.getY(0);
                float dx = x - lastX, dy = y - lastY;
                float distance = (float)Math.hypot(dx, dy);
                if (distance > 1f) {
                    int steps = Math.max(1, (int)Math.ceil(distance / 12f));
                    for (int i = 1; i <= steps; i++) {
                        float t = i / (float)steps;
                        addImpulse((lastX + dx*t) / width, (lastY + dy*t) / height, 0.32f);
                    }
                    lastX = x; lastY = y;
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_UP) {
                lastX = lastY = 0f;
            }
        }

        private void addImpulse(float u, float v, float amount) {
            int radius = Math.max(2, Math.min(10, prefs.getInt("size", 85) / 15));
            int cx = Math.max(radius + 1, Math.min(GRID_W - radius - 2, (int)(u * (GRID_W - 1))));
            // The rendered photo is vertically flipped in texture space, so map touch Y to the same orientation.
            int cy = Math.max(radius + 1, Math.min(GRID_H - radius - 2, (int)((1f - v) * (GRID_H - 1))));
            float strength = amount * (prefs.getInt("strength", 90) / 90f);
            // A soft, compact push into the water; the wave equation carries it outward.
            for (int oy = -radius; oy <= radius; oy++) for (int ox = -radius; ox <= radius; ox++) {
                float r2 = ox*ox + oy*oy;
                if (r2 <= radius * radius) {
                    float weight = (float)Math.exp(-r2 / (radius * radius * 0.48f));
                    current[(cy + oy) * GRID_W + cx + ox] -= strength * weight;
                }
            }
        }

        private void simulate() {
            // Speed controls propagation; viscosity controls how quickly waves settle.
            // Keep the coefficient below 0.5 for stability of this 2-D explicit solver.
            int speedSetting = Math.max(20, Math.min(150, prefs.getInt("speed", 75)));
            int viscositySetting = Math.max(20, Math.min(150, prefs.getInt("viscosity", 80)));
            float wave = 0.34f + ((speedSetting - 20) / 130f) * 0.15f;
            float damping = 0.997f - ((viscositySetting - 20) / 130f) * 0.006f;
            for (int y = 1; y < GRID_H - 1; y++) {
                int row = y * GRID_W;
                for (int x = 1; x < GRID_W - 1; x++) {
                    int i = row + x;
                    float neighbours = current[i-1] + current[i+1] + current[i-GRID_W] + current[i+GRID_W];
                    float value = ((2f - 4f * wave) * current[i] - previous[i] + wave * neighbours) * damping;
                    if (value > 2f) value = 2f;
                    if (value < -2f) value = -2f;
                    next[i] = value;
                }
            }
            System.arraycopy(current, 0, previous, 0, current.length);
            System.arraycopy(next, 0, current, 0, current.length);
        }

        private void initEgl(SurfaceHolder holder) {
            releaseEgl();
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) return;
            int[] configAttrs = {EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1]; int[] count = new int[1];
            if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, count, 0) || count[0] == 0) return;
            int[] contextAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, contextAttrs, 0);
            int[] surfaceAttrs = {EGL14.EGL_NONE};
            surface = EGL14.eglCreateWindowSurface(display, configs[0], holder, surfaceAttrs, 0);
            if (context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE) return;
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return;
            program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
            if (program == 0) return;
            GLES20.glUseProgram(program);
            int[] ids = new int[2]; GLES20.glGenTextures(2, ids, 0);
            photoTexture = ids[0]; heightTexture = ids[1];
            setupTexture(photoTexture);
            setupTexture(heightTexture);
            ready = true;
        }

        private void setupTexture(int id) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        private void createPhotoTexture() {
            if (!ready) return;
            Bitmap bitmap = null;
            String uriString = prefs.getString("background_uri", null);
            if (uriString != null) {
                try (InputStream in = getContentResolver().openInputStream(Uri.parse(uriString))) {
                    bitmap = BitmapFactory.decodeStream(in);
                } catch (Exception ignored) {}
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTexture);
            if (bitmap != null) {
                bitmap = applyExifOrientation(Uri.parse(uriString), bitmap);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
                bitmap.recycle();
            } else {
                ByteBuffer pixels = ByteBuffer.allocateDirect(4*4*4).order(ByteOrder.nativeOrder());
                for (int y=0;y<4;y++) for(int x=0;x<4;x++) {
                    float t=y/3f; pixels.put((byte)(4+3*x)); pixels.put((byte)(65+90*t)); pixels.put((byte)(105+100*t)); pixels.put((byte)255);
                }
                pixels.position(0);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D,0,GLES20.GL_RGBA,4,4,0,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,pixels);
            }
        }

        private void createHeightTexture() {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, heightTexture);
            for (int i=0;i<heightBytes.length;i++) heightBytes[i]=(byte)128;
            heightBuffer.clear(); heightBuffer.put(heightBytes); heightBuffer.position(0);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D,0,GLES20.GL_LUMINANCE,GRID_W,GRID_H,0,GLES20.GL_LUMINANCE,GLES20.GL_UNSIGNED_BYTE,heightBuffer);
        }

        private Bitmap applyExifOrientation(Uri uri, Bitmap bitmap) {
            if (Build.VERSION.SDK_INT < 24) return bitmap;
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in != null) orientation = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            } catch (Exception ignored) { return bitmap; }
            float w=bitmap.getWidth(), h=bitmap.getHeight(); float[] values;
            switch (orientation) {
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: values=new float[]{-1,0,w,0,1,0,0,0,1}; break;
                case ExifInterface.ORIENTATION_ROTATE_180: values=new float[]{-1,0,w,0,-1,h,0,0,1}; break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL: values=new float[]{1,0,0,0,-1,h,0,0,1}; break;
                case ExifInterface.ORIENTATION_TRANSPOSE: values=new float[]{0,1,0,1,0,0,0,0,1}; break;
                case ExifInterface.ORIENTATION_ROTATE_90: values=new float[]{0,-1,h,1,0,0,0,0,1}; break;
                case ExifInterface.ORIENTATION_TRANSVERSE: values=new float[]{0,-1,h,-1,0,w,0,0,1}; break;
                case ExifInterface.ORIENTATION_ROTATE_270: values=new float[]{0,1,0,-1,0,w,0,0,1}; break;
                default: return bitmap;
            }
            Matrix m=new Matrix(); m.setValues(values);
            try { Bitmap corrected=Bitmap.createBitmap(bitmap,0,0,bitmap.getWidth(),bitmap.getHeight(),m,true); if(corrected!=bitmap) bitmap.recycle(); return corrected; }
            catch(Exception ignored) { return bitmap; }
        }

        @Override public void onSharedPreferenceChanged(SharedPreferences p, String key) {
            if ("background_uri".equals(key)) { textureReloadPending=true; if(visible) handler.post(drawRunnable); }
        }

        private void drawFrame() {
            if (!ready || display==EGL14.EGL_NO_DISPLAY || surface==EGL14.EGL_NO_SURFACE) return;
            if (!EGL14.eglMakeCurrent(display,surface,surface,context)) return;
            if (textureReloadPending) { textureReloadPending=false; createPhotoTexture(); }
            long now=System.nanoTime();
            if(lastFrameNanos==0) lastFrameNanos=now;
            // Two stable solver substeps per 60 Hz frame make waves travel more quickly
            // without pushing the 2-D solver beyond its stability limit.
            simulate();
            simulate();
            lastFrameNanos=now;
            int strength=prefs.getInt("strength",90);
            float scale=(0.45f + strength/100f*0.8f);
            for(int i=0;i<heightBytes.length;i++) {
                int encoded=128+Math.round(current[i]*42f*scale);
                if(encoded<0) encoded=0; if(encoded>255) encoded=255;
                heightBytes[i]=(byte)encoded;
            }
            heightBuffer.clear(); heightBuffer.put(heightBytes); heightBuffer.position(0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,heightTexture);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D,0,0,0,GRID_W,GRID_H,GLES20.GL_LUMINANCE,GLES20.GL_UNSIGNED_BYTE,heightBuffer);

            GLES20.glViewport(0,0,width,height);
            GLES20.glClearColor(0.02f,0.12f,0.20f,1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(program);
            int pos=GLES20.glGetAttribLocation(program,"aPosition"), uv=GLES20.glGetAttribLocation(program,"aTexCoord");
            vertices.position(0); GLES20.glEnableVertexAttribArray(pos); GLES20.glVertexAttribPointer(pos,2,GLES20.GL_FLOAT,false,16,vertices);
            vertices.position(2); GLES20.glEnableVertexAttribArray(uv); GLES20.glVertexAttribPointer(uv,2,GLES20.GL_FLOAT,false,16,vertices);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,photoTexture);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"uPhoto"),0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,heightTexture);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"uHeight"),1);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program,"uTexel"),1f/GRID_W,1f/GRID_H);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program,"uStrength"),Math.max(0.2f,Math.min(1.8f,strength/90f)));
            indices.position(0); GLES20.glDrawElements(GLES20.GL_TRIANGLES,indexCount,GLES20.GL_UNSIGNED_SHORT,indices);
            EGL14.eglSwapBuffers(display,surface);
        }

        private void releaseEgl() {
            ready=false;
            if(display!=EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT);
                if(surface!=EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,surface);
                if(context!=EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display,context);
                EGL14.eglTerminate(display);
            }
            display=EGL14.EGL_NO_DISPLAY; context=EGL14.EGL_NO_CONTEXT; surface=EGL14.EGL_NO_SURFACE;
        }

        private int createProgram(String vertex,String fragment) {
            int vs=compile(GLES20.GL_VERTEX_SHADER,vertex), fs=compile(GLES20.GL_FRAGMENT_SHADER,fragment);
            if(vs==0||fs==0) return 0;
            int p=GLES20.glCreateProgram(); GLES20.glAttachShader(p,vs); GLES20.glAttachShader(p,fs); GLES20.glLinkProgram(p);
            int[] status=new int[1]; GLES20.glGetProgramiv(p,GLES20.GL_LINK_STATUS,status,0);
            if(status[0]==0) { android.util.Log.e("BlueWaterTouch",GLES20.glGetProgramInfoLog(p)); GLES20.glDeleteProgram(p); return 0; }
            GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs); return p;
        }
        private int compile(int type,String source) {
            int s=GLES20.glCreateShader(type); GLES20.glShaderSource(s,source); GLES20.glCompileShader(s);
            int[] status=new int[1]; GLES20.glGetShaderiv(s,GLES20.GL_COMPILE_STATUS,status,0);
            if(status[0]==0) { android.util.Log.e("BlueWaterTouch",GLES20.glGetShaderInfoLog(s)); GLES20.glDeleteShader(s); return 0; }
            return s;
        }

        private final String VERTEX_SHADER =
                "precision highp float; attribute vec2 aPosition; attribute vec2 aTexCoord; varying vec2 vUv; " +
                "void main(){vUv=aTexCoord;gl_Position=vec4(aPosition,0.0,1.0);} ";
        private final String FRAGMENT_SHADER =
                "precision mediump float; varying vec2 vUv; uniform sampler2D uPhoto; uniform sampler2D uHeight; " +
                "uniform vec2 uTexel; uniform float uStrength; " +
                "void main(){" +
                "float l=texture2D(uHeight,vUv-vec2(uTexel.x,0.0)).r;" +
                "float r=texture2D(uHeight,vUv+vec2(uTexel.x,0.0)).r;" +
                "float d=texture2D(uHeight,vUv-vec2(0.0,uTexel.y)).r;" +
                "float u=texture2D(uHeight,vUv+vec2(0.0,uTexel.y)).r;" +
                "vec2 slope=vec2(r-l,u-d);" +
                "vec2 offset=slope*(0.55*uStrength);" +
                "vec2 sampleUv=clamp(vUv+offset,vec2(0.001),vec2(0.999));" +
                "vec4 color=texture2D(uPhoto,sampleUv);" +
                "float shine=clamp(length(slope)*1.8,0.0,0.10);" +
                "color.rgb+=vec3(0.45,0.72,0.82)*shine;" +
                "gl_FragColor=color;}";
    }
}
