package com.yingju.service.reverse;

import java.io.IOException;

/**
 * [v286] 视频超过体积硬上限时抛出的异常。
 *
 * <p><b>为什么要单开一个类型</b>：{@link DouyinLinkResolver#download} 对「下载失败」的策略是
 * <b>换下一个候选 URL 重试</b>（抖音同一档码率会下发多个 CDN 候选，单个节点 403 是常态）。
 * 但「视频超过 100MB」不是链路问题、是**这个视频本身不允许解析**，
 * 换候选只会把同样的超大文件再下一遍。所以必须能把它和普通 IO 失败区分开。
 */
public class VideoTooLargeException extends IOException {

    public VideoTooLargeException(String message) {
        super(message);
    }
}
