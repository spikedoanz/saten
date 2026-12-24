/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.shell;

import android.content.Context;
import com.facebook.react.bridge.BridgeReactContext;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.uimanager.events.BatchEventDispatchedListener;
import com.facebook.react.uimanager.events.Event;
import com.facebook.react.uimanager.events.EventDispatcher;
import com.facebook.react.uimanager.events.EventDispatcherListener;
import com.facebook.react.uimanager.events.EventDispatcherProvider;
import com.reactnativepagerview.event.PageSelectedEvent;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A React application context with no React instance, just enough for ComposePagerView: the pager
 * casts its context to ReactContext and sends its events through UIManagerHelper, which asks the
 * application context for its EventDispatcher via the internal EventDispatcherProvider interface.
 * Written in Java because Kotlin code outside React Native cannot implement that interface. The
 * dispatcher records the pages of the PageSelectedEvents the pager sends, which are what moves the
 * app's tab navigator.
 */
public final class PagerTestReactContexts {
  private PagerTestReactContexts() {}

  public static ReactApplicationContext create(Context context) {
    return new RecordingContext(context);
  }

  /** Every page a PageSelectedEvent reported, in order. */
  public static List<Integer> selectedPages(ReactApplicationContext context) {
    List<Integer> pages = new ArrayList<>();
    for (Event<?> event : ((RecordingContext) context).dispatcher.events) {
      if (event instanceof PageSelectedEvent) {
        pages.add(positionOf((PageSelectedEvent) event));
      }
    }
    return pages;
  }

  private static int positionOf(PageSelectedEvent event) {
    try {
      Field field = PageSelectedEvent.class.getDeclaredField("mPosition");
      field.setAccessible(true);
      return field.getInt(event);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("PageSelectedEvent no longer has mPosition", e);
    }
  }

  private static final class RecordingContext extends BridgeReactContext
      implements EventDispatcherProvider {
    final RecordingDispatcher dispatcher = new RecordingDispatcher();

    RecordingContext(Context context) {
      super(context);
    }

    @Override
    public EventDispatcher getEventDispatcher() {
      return dispatcher;
    }
  }

  private static final class RecordingDispatcher implements EventDispatcher {
    final List<Event<?>> events = new CopyOnWriteArrayList<>();

    @Override
    public void dispatchEvent(Event<?> event) {
      events.add(event);
    }

    @Override
    public void dispatchAllEvents() {}

    @Override
    public void addListener(EventDispatcherListener listener) {}

    @Override
    public void removeListener(EventDispatcherListener listener) {}

    @Override
    public void addBatchEventDispatchedListener(BatchEventDispatchedListener listener) {}

    @Override
    public void removeBatchEventDispatchedListener(BatchEventDispatchedListener listener) {}

    @Override
    public void onCatalystInstanceDestroyed() {}
  }
}
