package io.github.grandtheory.moss.application.port;

import io.github.grandtheory.moss.domain.ConfirmationResult;
import io.github.grandtheory.moss.domain.ConfirmationTarget;

/** 确认方案 payload/result JSON 编解码；application 不依赖 JSON 库。 */
public interface ConfirmationCodec {

    String encodeTarget(ConfirmationTarget target);

    ConfirmationTarget decodeTarget(String json);

    String encodeResult(ConfirmationResult result);

    ConfirmationResult decodeResult(String json);
}
