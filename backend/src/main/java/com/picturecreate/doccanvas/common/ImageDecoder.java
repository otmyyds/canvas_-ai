package com.picturecreate.doccanvas.common;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Iterator;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * 图片安全解码工具：先通过 ImageReader 读取文件头里的宽高并校验上限，再真正解码像素。
 * 避免小体积高压缩比图片在尺寸检查前就被完整解码导致 OOM。
 */
public final class ImageDecoder {

    private ImageDecoder() {
    }

    public static BufferedImage readBounded(byte[] bytes, int maxWidth, int maxHeight, long maxPixels) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("图片数据为空");
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) {
                throw new IllegalArgumentException("图片格式无法识别");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("图片格式无法识别");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > maxWidth || height > maxHeight
                        || (long) width * height > maxPixels) {
                    throw new IllegalArgumentException("图片尺寸过大，最大支持 " + maxWidth + "x" + maxHeight);
                }
                BufferedImage image = reader.read(0);
                if (image == null) {
                    throw new IllegalArgumentException("图片格式无法识别");
                }
                return image;
            } finally {
                reader.dispose();
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("图片格式无法识别", exception);
        }
    }
}
