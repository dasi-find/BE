package com.dasifind.backend.domain.searchcard.image.storage;

import com.dasifind.backend.domain.searchcard.image.config.S3Properties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.ByteArrayInputStream;
import java.time.Duration;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class S3ImageStorageTest {
    private final S3Client client = mock();
    private final S3ImageStorage storage = new S3ImageStorage(client, mock(),
            new S3Properties("local-test", "ap-northeast-2", Duration.ofMinutes(1)));

    @Test
    void requestIncludesOneExtraByteToDetectTruncation() {
        when(client.getObject(any(GetObjectRequest.class))).thenReturn(content(3));
        assertThat(storage.read("test.jpg", 3)).hasSize(3);
        var request = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(client).getObject(request.capture());
        assertThat(request.getValue().range()).isEqualTo("bytes=0-3");
        assertThat(request.getValue().key()).isEqualTo("test.jpg");
        assertThat(request.getValue().overrideConfiguration().orElseThrow().apiCallTimeout()).isPresent();
    }

    @Test
    void refusesOversizedResponseInsteadOfComparingItsPrefix() {
        when(client.getObject(any(GetObjectRequest.class))).thenReturn(content(4));
        assertThatThrownBy(() -> storage.read("test.jpg", 3)).isInstanceOf(ImageStorageException.class);
    }

    private ResponseInputStream<GetObjectResponse> content(int length) {
        return new ResponseInputStream<>(GetObjectResponse.builder().build(), new ByteArrayInputStream(new byte[length]));
    }
}
