package bus

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func TestPublishSubscribe(t *testing.T) {
	b := NewMem()
	ch, cancel := b.Subscribe("topic")
	defer cancel()
	b.Publish("topic", "hello")
	select {
	case got := <-ch:
		require.Equal(t, "hello", got)
	case <-time.After(time.Second):
		t.Fatal("no delivery")
	}
}

func TestSlowSubscriberDoesNotBlock(t *testing.T) {
	b := NewMem()
	_, cancel := b.Subscribe("t") // never drained
	defer cancel()
	done := make(chan struct{})
	go func() {
		for i := range 100 {
			b.Publish("t", i)
		}
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("publish blocked on slow subscriber")
	}
}

func TestUnsubscribe(t *testing.T) {
	b := NewMem()
	ch, cancel := b.Subscribe("t")
	cancel()
	b.Publish("t", 1)
	select {
	case <-ch:
		t.Fatal("got msg after cancel")
	case <-time.After(50 * time.Millisecond):
	}
}
