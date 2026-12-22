package dev.purefps.core;

import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.NoSuchElementException;

/**
 * File FIFO circulaire adossée à un tableau Object[] qui étend LinkedList<E> afin de satisfaire
 * la signature bytecode de Lists.newLinkedList() dans RenderGlobal.setupTerrain sans allouer
 * un seul LinkedList$Node pendant le parcours BFS de visibilité des chunks.
 */
public final class FastArrayQueueList<E> extends LinkedList<E> {

    private static final long serialVersionUID = 1L;

    private Object[] elements;
    private int head;
    private int tail;

    private static final int MAX_CAPACITY = 1 << 30;

    public FastArrayQueueList(int initialPowerOfTwoCapacity) {
        int cap = 16;
        int target = Math.min(Math.max(initialPowerOfTwoCapacity, 16), MAX_CAPACITY);
        while (cap < target) {
            cap <<= 1;
        }
        this.elements = new Object[cap];
    }

    @Override
    public boolean add(E e) {
        Object[] buf = this.elements;
        int mask = buf.length - 1;
        int nextTail = (this.tail + 1) & mask;
        if (nextTail == this.head) {
            if (buf.length >= MAX_CAPACITY) {
                throw new IllegalStateException("FastArrayQueueList capacity overflow");
            }
            buf[this.tail] = e;
            grow();
        } else {
            buf[this.tail] = e;
            this.tail = nextTail;
        }
        return true;
    }

    @Override
    public void addLast(E e) {
        add(e);
    }

    @Override
    public boolean offer(E e) {
        return add(e);
    }

    @Override
    public boolean offerLast(E e) {
        return add(e);
    }

    @Override
    @SuppressWarnings("unchecked")
    public E poll() {
        int h = this.head;
        if (h == this.tail) {
            return null;
        }
        Object[] buf = this.elements;
        E result = (E) buf[h];
        buf[h] = null;
        this.head = (h + 1) & (buf.length - 1);
        return result;
    }

    @Override
    public E pollFirst() {
        return poll();
    }

    @Override
    public E remove() {
        if (this.head == this.tail) {
            throw new NoSuchElementException();
        }
        return poll();
    }

    @Override
    public E removeFirst() {
        return remove();
    }

    @Override
    @SuppressWarnings("unchecked")
    public E peek() {
        return (this.head == this.tail) ? null : (E) this.elements[this.head];
    }

    @Override
    public E peekFirst() {
        return peek();
    }

    @Override
    public E element() {
        if (this.head == this.tail) {
            throw new NoSuchElementException();
        }
        return peek();
    }

    @Override
    public E getFirst() {
        return element();
    }

    @Override
    @SuppressWarnings("unchecked")
    public E get(int index) {
        int sz = size();
        if (index < 0 || index >= sz) {
            throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + sz);
        }
        return (E) this.elements[(this.head + index) & (this.elements.length - 1)];
    }

    @Override
    public boolean isEmpty() {
        return this.head == this.tail;
    }

    @Override
    public int size() {
        return (this.tail - this.head) & (this.elements.length - 1);
    }

    @Override
    public void clear() {
        int h = this.head;
        int t = this.tail;
        if (h != t) {
            Object[] buf = this.elements;
            if (h < t) {
                Arrays.fill(buf, h, t, null);
            } else {
                Arrays.fill(buf, h, buf.length, null);
                Arrays.fill(buf, 0, t, null);
            }
        }
        this.head = 0;
        this.tail = 0;
    }

    @Override
    public Object[] toArray() {
        int sz = size();
        Object[] out = new Object[sz];
        if (sz > 0) {
            Object[] buf = this.elements;
            int mask = buf.length - 1;
            int h = this.head;
            for (int i = 0; i < sz; i++) {
                out[i] = buf[(h + i) & mask];
            }
        }
        return out;
    }

    @Override
    public Iterator<E> iterator() {
        return new Iterator<E>() {
            private int cursor = 0;
            private final int count = size();

            @Override
            public boolean hasNext() {
                return cursor < count;
            }

            @Override
            @SuppressWarnings("unchecked")
            public E next() {
                if (cursor >= count) {
                    throw new NoSuchElementException();
                }
                Object[] buf = FastArrayQueueList.this.elements;
                E val = (E) buf[(FastArrayQueueList.this.head + cursor) & (buf.length - 1)];
                cursor++;
                return val;
            }
        };
    }

    private void grow() {
        Object[] oldBuf = this.elements;
        int oldCap = oldBuf.length;
        if (oldCap >= MAX_CAPACITY) {
            throw new IllegalStateException("FastArrayQueueList capacity overflow");
        }
        int newCap = oldCap << 1;
        Object[] newBuf = new Object[newCap];
        int h = this.head;
        int right = oldCap - h;
        System.arraycopy(oldBuf, h, newBuf, 0, right);
        System.arraycopy(oldBuf, 0, newBuf, right, h);
        this.elements = newBuf;
        this.head = 0;
        this.tail = oldCap;
    }
}
