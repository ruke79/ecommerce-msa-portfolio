package com.project.common.constants;

public enum FileType {

    PNG("png"),
    JPEG("jpeg"),
    JPG("jpg"),
    /**
     * 값은 {@code "gif"} — 확장자 검사는 업로드를 거르는 유일한 관문이라, 값이 틀리면
     * {@code .gif} 이미지는 거부되고 엉뚱한 확장자가 이미지로 통과한다.
     * 이 목록은 {@code FileUtil.getFilePath} 가 쓴다(프로필 이미지 업로드).
     * [JA] 値は {@code "gif"} — 拡張子検査はアップロードを弾く唯一の関門なので、値が違うと {@code .gif} 画像は拒否され、
     *      見当違いの拡張子が画像として通る。この一覧は {@code FileUtil.getFilePath} が使う(プロフィール画像アップロード)。
     */
    GIF("gif"),
    WEBP("webp");

    private final String extension;
    
    FileType(String extension) {
        this.extension = extension;
    }

    public String getExtension() {
        return extension;
    }
}