package com.citymate.messaging;

public interface EventPublisher {
  void publish(BusinessEvent event);
}
