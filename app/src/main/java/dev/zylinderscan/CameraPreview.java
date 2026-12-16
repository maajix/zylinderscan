package dev.zylinderscan;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

final class CameraPreview {
    private static final float[] QUAD = {-1, -1, 1, -1, -1, 1, 1, 1};
    private final FloatBuffer positions = buffer(QUAD.length);
    private final FloatBuffer textureCoordinates = buffer(QUAD.length);
    private int program;
    private int positionAttribute;
    private int textureAttribute;
    int texture;

    CameraPreview() {
        positions.put(QUAD).rewind();
        int[] handles = new int[1];
        GLES20.glGenTextures(1, handles, 0);
        texture = handles[0];
        int target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        GLES20.glBindTexture(target, texture);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        int vertex = shader(GLES20.GL_VERTEX_SHADER, """
                attribute vec2 position;
                attribute vec2 coordinate;
                varying vec2 uv;
                void main() { gl_Position = vec4(position, 0.0, 1.0); uv = coordinate; }
                """);
        int fragment = shader(GLES20.GL_FRAGMENT_SHADER, """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 uv;
                uniform samplerExternalOES cameraImage;
                void main() { gl_FragColor = texture2D(cameraImage, uv); }
                """);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, handles, 0);
        if (handles[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(program));
        positionAttribute = GLES20.glGetAttribLocation(program, "position");
        textureAttribute = GLES20.glGetAttribLocation(program, "coordinate");
        GLES20.glUseProgram(program);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "cameraImage"), 0);
    }

    void draw(Frame frame) {
        if (frame.getTimestamp() == 0) return;
        positions.rewind();
        textureCoordinates.rewind();
        frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                positions, Coordinates2d.TEXTURE_NORMALIZED, textureCoordinates);
        positions.rewind();
        textureCoordinates.rewind();
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
        GLES20.glVertexAttribPointer(positionAttribute, 2, GLES20.GL_FLOAT, false, 0, positions);
        GLES20.glVertexAttribPointer(textureAttribute, 2, GLES20.GL_FLOAT, false, 0, textureCoordinates);
        GLES20.glEnableVertexAttribArray(positionAttribute);
        GLES20.glEnableVertexAttribArray(textureAttribute);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(positionAttribute);
        GLES20.glDisableVertexAttribArray(textureAttribute);
    }

    private static FloatBuffer buffer(int floats) {
        return ByteBuffer.allocateDirect(floats * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private static int shader(int type, String source) {
        int handle = GLES20.glCreateShader(type);
        GLES20.glShaderSource(handle, source);
        GLES20.glCompileShader(handle);
        int[] status = new int[1];
        GLES20.glGetShaderiv(handle, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) throw new IllegalStateException(GLES20.glGetShaderInfoLog(handle));
        return handle;
    }
}
