package com.autota.server.domain.problem;

import com.autota.server.domain.problem.service.PytestCaseExtractor;
import com.autota.server.global.common.ApiErrorResponse.FieldError;
import com.autota.server.global.exception.BusinessException;
import com.autota.server.global.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** 실제 Python을 띄운다. */
class PytestCaseExtractorTest {
    private final PytestCaseExtractor extractor = new PytestCaseExtractor(List.of("python"), JsonMapper.builder().build());

    @Test
    void 최상위_일반_함수만_정의_순서대로_뽑는다() {
        String code = String.join("\r\n",
                "import os; os._exit(3)",          // 실행하지 않으므로 아무 일도 없다
                "def test_b(): pass",
                "def helper(): pass",
                "class TestA:",
                "    def test_in(self): pass",
                "async def test_async(): pass",
                "s = '''",
                "def test_str(): pass",
                "'''",
                "if 1:",
                "    def test_if(): pass",
                "def test_합(): pass",
                "def test_a(): pass", "");

        assertThat(extractor.extract("publicTestCode", code)).containsExactly("test_b", "test_합", "test_a");
        assertThat(extractor.extract("publicTestCode", "x = 1\n")).isEmpty();
    }

    @Test
    void 읽을_수_없거나_이름이_겹치면_그_필드의_400이다() {
        assertError("x=1\ndef test_a(:\n", "2번째 줄 문법 오류: ");
        assertError("def test_a(): pass\ndef test_a(): pass\n", "테스트 함수 이름이 겹칩니다: test_a");
        assertError("x = " + "(".repeat(5000) + ")".repeat(5000), "");
        assertError("def test_a(): pass\n\0", "");
        assertError("def test_a(): pass\n# \ud800", "읽을 수 없는 코드입니다");   // 짝 없는 서로게이트
        // 구문 분석은 되지만 import할 수 없는 파일. 받으면 모든 제출이 RE가 된다.
        assertError("def test_a(): pass\nreturn 1\n", "2번째 줄 문법 오류: ");
        assertError("def test_a(x, x): pass\n", "1번째 줄 문법 오류: ");
    }

    private void assertError(String code, String reason) {
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> extractor.extract("hiddenTestCode", code));
        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT);
        FieldError error = e.getErrors().getFirst();
        assertThat(error.field()).isEqualTo("hiddenTestCode");
        assertThat(error.rejectedValue()).isNull();
        assertThat(error.reason()).startsWith(reason).isNotBlank();
    }

    @Test
    void Python이_없으면_400이_아니라_서버_오류다() {
        PytestCaseExtractor broken = new PytestCaseExtractor(List.of("no-such-python"), JsonMapper.builder().build());

        assertThatThrownBy(() -> broken.extract("publicTestCode", "x")).isInstanceOf(IllegalStateException.class);
    }
}
