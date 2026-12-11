package io.github.devoracode.feignauth.feign;

import feign.Response;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 读取并限制 Feign 错误响应正文，供错误解码与过期令牌检测共用。
 *
 * <p>正文最多保留 {@link #MAX_ERROR_BODY_BYTES}，同时探测是否完整读完；读取失败时保留已读字节并标记为不完整。
 *
 * @author devoracode
 * @since 2.3.0
 */
@Slf4j
final class ResponseBodyReader {

	static final int MAX_ERROR_BODY_BYTES = 64 * 1024;

	private static final int CHUNK_SIZE = 8192;

	private ResponseBodyReader() {
	}

	/**
	 * 读取至多 {@link #MAX_ERROR_BODY_BYTES} 的正文，并探测是否到达末尾。
	 * @param body Feign 响应正文
	 * @return 已读字节与完整性标记
	 */
	static BodyPreview read(Response.Body body) {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		boolean complete = false;
		try {
			InputStream in = body.asInputStream();
			byte[] chunk = new byte[CHUNK_SIZE];
			while (buffer.size() < MAX_ERROR_BODY_BYTES) {
				int read = in.read(chunk, 0, Math.min(chunk.length, MAX_ERROR_BODY_BYTES - buffer.size()));
				if (read <= 0) {
					return new BodyPreview(buffer.toByteArray(), read == -1);
				}
				buffer.write(chunk, 0, read);
			}
			complete = in.read() == -1;
		}
		catch (IOException ex) {
			if (log.isWarnEnabled()) {
				log.warn("Failed to read response body", ex);
			}
		}
		return new BodyPreview(buffer.toByteArray(), complete);
	}

	/**
	 * 为异常重建大小受限的正文，复用已读预览，避免再次消费响应流。
	 * @param response 原始响应
	 * @param preview 已读取的正文预览，可为 {@code null}
	 * @return 正文大小受限的响应
	 */
	static Response bounded(Response response, BodyPreview preview) {
		if (response.body() == null) {
			return response;
		}
		BodyPreview boundedPreview = (preview != null) ? preview : read(response.body());
		return response.toBuilder().body(boundedPreview.getBytes()).build();
	}

	/** 已读取的正文与完整性标记。 */
	@Getter
	static final class BodyPreview {

		/** 已读取的字节。例：{@code preview.getBytes()}。 */
		private final byte[] bytes;

		/** 是否完整读到正文末尾。例：{@code preview.isComplete()}。 */
		private final boolean complete;

		private BodyPreview(byte[] bytes, boolean complete) {
			this.bytes = bytes;
			this.complete = complete;
		}

	}

}
