/*******************************************************************************
* Copyright (c) 2026 Kevin Gatera and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Kevin Gatera - standalone launcher for the debugger core
*******************************************************************************/

package com.microsoft.java.debug.standalone;

import java.io.File;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.DebugSettings;
import com.microsoft.java.debug.core.IEvaluatableBreakpoint;
import com.microsoft.java.debug.core.JavaBreakpointLocation;
import com.microsoft.java.debug.core.adapter.HotCodeReplaceEvent;
import com.microsoft.java.debug.core.adapter.ICompletionsProvider;
import com.microsoft.java.debug.core.adapter.IDebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.IHotCodeReplaceProvider;
import com.microsoft.java.debug.core.adapter.ISourceLookUpProvider;
import com.microsoft.java.debug.core.adapter.IVirtualMachineManagerProvider;
import com.microsoft.java.debug.core.adapter.ProtocolServer;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.protocol.Messages;
import com.microsoft.java.debug.core.protocol.Types.CompletionItem;
import com.microsoft.java.debug.core.protocol.Types;
import com.microsoft.java.debug.core.protocol.Types.SourceBreakpoint;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.ClassType;
import com.sun.jdi.Method;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.PathSearchingVirtualMachine;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachineManager;

import io.reactivex.Observable;

/**
 * The debugger core over stdio, with no language server. It serves a client
 * that attaches to a JVM started with a JDWP agent, sets breakpoints by
 * method (Class#method) or by source line, steps, and reads stacks and
 * variables, with what collections, maps and objects hold. Expression
 * evaluation, completions and hot code replace need a Java compiler and are
 * not offered.
 */
public final class Main {
    static final Logger LOGGER = Logger.getLogger(Configuration.LOGGER_NAME);

    private Main() {
    }

    /**
     * Serve one debug session on stdin and stdout, then exit.
     */
    public static void main(String[] args) {
        LOGGER.setLevel(Level.WARNING);
        // toString() is the program's own code: looking at a value must not run it.
        DebugSettings.getCurrent().showToString = false;
        ProviderContext providers = new ProviderContext();
        providers.registerProvider(IVirtualMachineManagerProvider.class, new VirtualMachines());
        providers.registerProvider(ISourceLookUpProvider.class, new SourceFiles());
        providers.registerProvider(IEvaluationProvider.class, new JdkCalls());
        providers.registerProvider(IHotCodeReplaceProvider.class, new NoHotCodeReplace());
        providers.registerProvider(ICompletionsProvider.class, new NoCompletions());
        new ProtocolServer(System.in, System.out, providers) {
            // The session ends with its disconnect: the debuggee is already
            // released or ended when the answer is sent.
            @Override
            public void sendResponse(Messages.Response response) {
                if (response.body instanceof Types.Capabilities) {
                    ((Types.Capabilities) response.body).supportsLineStops = true;
                }
                super.sendResponse(response);
                if ("disconnect".equals(response.command)) {
                    System.exit(0);
                }
            }
        }.run();
        System.exit(0);
    }

    private static final class VirtualMachines implements IVirtualMachineManagerProvider {
        @Override
        public VirtualMachineManager getVirtualMachineManager() {
            return Bootstrap.virtualMachineManager();
        }
    }

    /** A class's source is its JDWP source path under one of the session's sourcePaths. */
    private static final class SourceFiles implements ISourceLookUpProvider {
        private String[] roots = new String[0];
        private IDebugAdapterContext context;
        private LineIndex index;

        @Override
        public void initialize(IDebugAdapterContext context, Map<String, Object> options) {
            this.context = context;
            if (context.getSourcePaths() != null) {
                roots = context.getSourcePaths();
            }
        }

        @Override
        public boolean supportsRealtimeBreakpointVerification() {
            return false;
        }

        @Override
        public String[] getFullyQualifiedName(String uri, int[] lines, int[] columns) {
            return new String[lines.length];
        }

        /**
         * A line's class is one compiled from its file with code on that line.
         * The core also watches that class's nested, local and anonymous
         * classes (Class$*), so a line inside one of them still stops.
         */
        @Override
        public JavaBreakpointLocation[] getBreakpointLocations(String uri, SourceBreakpoint[] breakpoints) {
            String sourcePath = sourcePathOf(uri);
            JavaBreakpointLocation[] locations = new JavaBreakpointLocation[breakpoints.length];
            for (int i = 0; i < breakpoints.length; i++) {
                locations[i] = new JavaBreakpointLocation(breakpoints[i].line, breakpoints[i].column);
                locations[i].setClassName(sourcePath == null ? null : index().classAt(sourcePath, breakpoints[i].line));
            }
            return locations;
        }

        @Override
        public String getBreakpointRefusal(String uri, int line) {
            String sourcePath = sourcePathOf(uri);
            return sourcePath != null && index().hasFile(sourcePath) ? "no-code" : "not-in-program";
        }

        /** The file's path under the source path it lies in, or null. */
        private String sourcePathOf(String uri) {
            if (uri == null || !uri.endsWith(".java")) {
                return null;
            }
            Path file = Paths.get(uri.startsWith("file:") ? URI.create(uri).getPath() : uri).normalize();
            Path best = null;
            for (String root : roots) {
                Path base = Paths.get(root).normalize();
                if (file.startsWith(base) && (best == null || base.getNameCount() > best.getNameCount())) {
                    best = base;
                }
            }
            return best == null ? null : best.relativize(file).toString().replace(File.separatorChar, '/');
        }

        /** Read once: the classes are compiled before the program starts. */
        private synchronized LineIndex index() {
            if (index == null) {
                List<Path> folders = new ArrayList<>();
                if (context.getDebugSession() != null
                        && context.getDebugSession().getVM() instanceof PathSearchingVirtualMachine) {
                    PathSearchingVirtualMachine vm = (PathSearchingVirtualMachine) context.getDebugSession().getVM();
                    for (String entry : vm.classPath()) {
                        folders.add(Paths.get(vm.baseDirectory()).resolve(entry).normalize());
                    }
                }
                index = new LineIndex(folders);
            }
            return index;
        }

        @Override
        public String getSourceFileURI(String fullyQualifiedName, String sourcePath) {
            for (String root : roots) {
                File file = new File(root, sourcePath);
                if (file.isFile()) {
                    return file.getPath();
                }
            }
            return null;
        }

        @Override
        public String getSourceContents(String uri) {
            return "";
        }

        @Override
        public List<MethodInvocation> findMethodInvocations(String uri, int line) {
            return Collections.emptyList();
        }
    }

    /**
     * No expressions, only the calls that read a JDK collection or map (size,
     * toArray, entrySet, getKey, getValue). The program's methods are not run.
     */
    private static final class JdkCalls implements IEvaluationProvider {
        // The latest results, kept from the collector: toArray of Map.of makes
        // entries that only the array holds. A pause reads far fewer than this.
        private final Deque<ObjectReference> held = new ArrayDeque<>();

        private static CompletableFuture<Value> unsupported() {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("Evaluation is not offered."));
        }

        @Override
        public boolean isInEvaluation(ThreadReference thread) {
            return false;
        }

        @Override
        public CompletableFuture<Value> evaluate(String expression, ThreadReference thread, int depth) {
            return unsupported();
        }

        @Override
        public CompletableFuture<Value> evaluate(String expression, ObjectReference thisContext, ThreadReference thread) {
            return unsupported();
        }

        @Override
        public CompletableFuture<Value> evaluateForBreakpoint(IEvaluatableBreakpoint breakpoint, ThreadReference thread) {
            return unsupported();
        }

        @Override
        public CompletableFuture<Value> invokeMethod(ObjectReference thisContext, String methodName, String methodSignature,
                Value[] args, ThreadReference thread, boolean invokeSuper) {
            ReferenceType type = thisContext.referenceType();
            Method method = type instanceof ClassType
                    ? ((ClassType) type).concreteMethodByName(methodName, methodSignature) : null;
            if (method == null || !readsOnlyTheJdk(type, (ClassType) method.declaringType())) {
                return unsupported();
            }
            try {
                Value result = thisContext.invokeMethod(thread, method, Collections.emptyList(),
                        ObjectReference.INVOKE_SINGLE_THREADED);
                if (result instanceof ObjectReference) {
                    ((ObjectReference) result).disableCollection();
                    held.add((ObjectReference) result);
                    if (held.size() > 64) {
                        held.remove().enableCollection();
                    }
                }
                return CompletableFuture.completedFuture(result);
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        /**
         * A JDK object's methods stay in the JDK. On the program's own subclass
         * only a concrete JDK class's method does (ArrayList.toArray reads its
         * array): an abstract one (AbstractCollection.toArray) calls back into
         * the program's size() and get().
         */
        private static boolean readsOnlyTheJdk(ReferenceType type, ClassType declaring) {
            return declaring.name().startsWith("java.")
                    && (type.name().startsWith("java.") || !declaring.isAbstract());
        }

        @Override
        public void clearState(ThreadReference thread) {
        }
    }

    private static final class NoHotCodeReplace implements IHotCodeReplaceProvider {
        @Override
        public void onClassRedefined(Consumer<List<String>> consumer) {
        }

        @Override
        public CompletableFuture<List<String>> redefineClasses() {
            return CompletableFuture.completedFuture(Collections.emptyList());
        }

        @Override
        public Observable<HotCodeReplaceEvent> getEventHub() {
            return Observable.empty();
        }
    }

    private static final class NoCompletions implements ICompletionsProvider {
        @Override
        public List<CompletionItem> codeComplete(StackFrame frame, String snippet, int line, int column) {
            return Collections.emptyList();
        }
    }
}
