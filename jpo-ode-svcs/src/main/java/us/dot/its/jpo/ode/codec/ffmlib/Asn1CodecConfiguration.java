package us.dot.its.jpo.ode.codec.ffmlib;

import j2735ffm.MessageFrameCodec;
import java.nio.file.Path;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/** Creates the native codec when FFM mode is selected. */
@Configuration
public class Asn1CodecConfiguration {

  /** Creates the codec from the configured FFMLib library. */
  @Bean
  @Primary
  @Conditional(Asn1CodecModeConditions.Ffm.class)
  public MessageFrameCodec messageFrameCodec(FfmlibProperties properties) {
    // The ode.ffmlib settings apply only in FFM mode, so they are validated here, not on binding.
    properties.validate();
    Path nativeLibrary = FfmlibNativeLibraryLoader.resolve(properties.getNativeLibraryPath());
    return new MessageFrameCodec(
        properties.getTextBufferSize(),
        properties.getUperBufferSize(),
        properties.getErrorBufferSize(),
        nativeLibrary);
  }
}
