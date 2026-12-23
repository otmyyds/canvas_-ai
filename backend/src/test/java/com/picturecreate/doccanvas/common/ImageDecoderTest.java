package com.picturecreate.doccanvas.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("图片安全解码")
public class ImageDecoderTest {

    @Test
    @DisplayName("正常尺寸图片可解码")
    void decodesValidImage() throws IOException {
        byte[] png = png(32, 24);
        BufferedImage image = ImageDecoder.readBounded(png, 100, 100, 10_000);
        assertThat(image.getWidth()).isEqualTo(32);
        assertThat(image.getHeight()).isEqualTo(24);
    }

    @Test
    @DisplayName("读取文件头后发现超限尺寸直接拒绝，不进入像素解码")
    void rejectsOversizedImage() throws IOException {
        byte[] png = png(200, 10);
        assertThatThrownBy(() -> ImageDecoder.readBounded(png, 100, 100, 10_000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("图片尺寸过大");
        assertThatThrownBy(() -> ImageDecoder.readBounded(png, 1_000, 1_000, 1_000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("图片尺寸过大");
    }

    @Test
    @DisplayName("非法数据与空数据抛出参数错误")
    void rejectsInvalidBytes() {
        assertThatThrownBy(() -> ImageDecoder.readBounded(new byte[0], 10, 10, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ImageDecoder.readBounded("not an image".getBytes(), 10, 10, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }

    public static byte[] png(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }
}
