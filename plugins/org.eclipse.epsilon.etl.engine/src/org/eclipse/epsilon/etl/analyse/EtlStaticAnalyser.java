package org.eclipse.epsilon.etl.analyse;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.eclipse.epsilon.common.module.IModule;
import org.eclipse.epsilon.common.module.ModuleElement;
import org.eclipse.epsilon.common.module.ModuleMarker;
import org.eclipse.epsilon.common.parse.Position;
import org.eclipse.epsilon.common.parse.Region;
import org.eclipse.epsilon.eol.analyse.IModelFactory;
import org.eclipse.epsilon.eol.analyse.SimpleOperation;
import org.eclipse.epsilon.eol.dom.Annotation;
import org.eclipse.epsilon.eol.dom.AssignmentStatement;
import org.eclipse.epsilon.eol.dom.Expression;
import org.eclipse.epsilon.eol.dom.NameExpression;
import org.eclipse.epsilon.eol.dom.StatementBlock;
import org.eclipse.epsilon.eol.execute.context.FrameStack;
import org.eclipse.epsilon.eol.execute.context.FrameType;
import org.eclipse.epsilon.eol.execute.context.Variable;
import org.eclipse.epsilon.eol.types.EolAnyType;
import org.eclipse.epsilon.eol.types.EolCollectionType;
import org.eclipse.epsilon.eol.types.EolNativeType;
import org.eclipse.epsilon.eol.types.EolPrimitiveType;
import org.eclipse.epsilon.eol.types.EolType;
import org.eclipse.epsilon.erl.IErlModule;
import org.eclipse.epsilon.erl.analyse.ErlStaticAnalyser;
import org.eclipse.epsilon.erl.dom.ExtensibleNamedRule;
import org.eclipse.epsilon.etl.EtlModule;
import org.eclipse.epsilon.etl.dom.EquivalentAssignmentStatement;
import org.eclipse.epsilon.etl.dom.IEtlVisitor;
import org.eclipse.epsilon.etl.dom.TransformationRule;
import org.eclipse.epsilon.etl.execute.context.IEtlContext;
import org.eclipse.epsilon.etl.trace.TransformationTrace;

public class EtlStaticAnalyser extends ErlStaticAnalyser implements IEtlVisitor {

	public EtlStaticAnalyser(IModelFactory modelFactory) {
		super(modelFactory);
	}

	public EtlStaticAnalyser() {
	}

	/**
	 * Visits every part of a rule in the scope it is evaluated in at runtime (see
	 * {@link TransformationRule#appliesTo} and {@link TransformationRule#transform}).
	 */
	@Override
	public void visit(TransformationRule transformationRule) {
		// Annotations, such as $greedy, are evaluated outside the rule. $lazy ones are
		// visited earlier, by validateBeforePre.
		if (transformationRule.getAnnotationBlock() != null) {
			for (Annotation annotation : transformationRule.getAnnotationBlock().getAnnotations()) {
				if (!isLazyAnnotation(annotation)) {
					annotation.accept(this);
				}
			}
		}
		visitSuperRules(transformationRule, ((EtlModule) module).getTransformationRules());

		FrameStack frameStack = context.getFrameStack();
		frameStack.enterLocal(FrameType.UNPROTECTED, transformationRule);
		try {
			transformationRule.getSourceParameter().accept(this);

			// Initializers create the targets, so they only see the source parameter. As they,
			// like the guard, are not statements, the variables they see are recorded here
			// for completions.
			for (Optional<Expression> initializer : transformationRule.getTargetParameterInitializers()) {
				initializer.ifPresent(expression -> {
					recordVisibleVariables(expression);
					expression.accept(this);
				});
			}

			frameStack.put(new Variable("self", EolPrimitiveType.String));

			// The guard decides whether the targets are created, so it does not see them either
			if (transformationRule.getGuard() != null) {
				recordVisibleVariables(transformationRule.getGuard());
				transformationRule.getGuard().accept(this);
			}

			transformationRule.getTargetParameters().forEach(t -> t.accept(this));

			if (transformationRule.getBody() != null) {
				transformationRule.getBody().accept(this);
			}
		}
		finally {
			frameStack.leaveLocal(transformationRule);
		}
	}

	/**
	 * Target parameter initializers are children of a rule too, and can be plain names.
	 */
	@Override
	protected List<NameExpression> getSuperRuleNames(ExtensibleNamedRule rule) {
		List<NameExpression> names = super.getSuperRuleNames(rule);
		if (rule instanceof TransformationRule) {
			for (Optional<Expression> initializer : ((TransformationRule) rule).getTargetParameterInitializers()) {
				initializer.ifPresent(expression -> names.removeIf(name -> name == expression));
			}
		}
		return names;
	}

	/**
	 * The braces of a rule enclose both its guard and its body, so the statement block of
	 * its body has no braces, and no region, of its own. Takes it to run from the line after
	 * the guard, or from just after the rule's header if there is no guard, to the rule's
	 * closing brace, so that completions work anywhere in the body, e.g. on blank lines.
	 */
	@Override
	protected Region getBlockRegion(StatementBlock statementBlock) {
		ModuleElement body = statementBlock.getParent();
		if (body == null || !(body.getParent() instanceof TransformationRule)
				|| ((TransformationRule) body.getParent()).getBody() != body
				|| body.getParent().getRegion() == null) {
			return super.getBlockRegion(statementBlock);
		}
		TransformationRule rule = (TransformationRule) body.getParent();

		Position start = null;
		if (rule.getGuard() != null && rule.getGuard().getRegion() != null) {
			// The rest of the guard's last line is left to the guard, which may still be
			// being typed there
			start = new Position(rule.getGuard().getRegion().getEnd().getLine() + 1, 0);
		}
		else {
			// The header ends with the last parameter, initializer or extends name
			Position headerEnd = null;
			for (ModuleElement child : rule.getChildren()) {
				if (child != body && child != rule.getAnnotationBlock() && child.getRegion() != null
						&& (headerEnd == null || child.getRegion().getEnd().isAfter(headerEnd))) {
					headerEnd = child.getRegion().getEnd();
				}
			}
			start = headerEnd == null ? rule.getRegion().getStart()
				: new Position(headerEnd.getLine(), headerEnd.getColumn() + 1);
		}
		Position end = rule.getRegion().getEnd();
		return new Region(start, new Position(end.getLine(), end.getColumn()));
	}

	/**
	 * Unlike =, ::= assigns the equivalents of its value (see {@link EquivalentAssignmentStatement}),
	 * which depend on the rules that transform the value at runtime, so their type is not
	 * checked against the target.
	 */
	@Override
	public void visit(AssignmentStatement assignmentStatement) {
		if (!(assignmentStatement instanceof EquivalentAssignmentStatement)) {
			super.visit(assignmentStatement);
			return;
		}
		assignmentStatement.getValueExpression().accept(this);
		Expression targetExpression = assignmentStatement.getTargetExpression();
		targetExpression.accept(this);
		setResolvedType(assignmentStatement, getResolvedType(targetExpression));
	}

	@Override
	public List<ModuleMarker> validate(IModule imodule) {

		if (!(imodule instanceof EtlModule))
			return Collections.emptyList();

		return super.validate(imodule);
	}

	/**
	 * Registers the variables that {@link EtlModule} puts in the context before execution,
	 * and the operations of {@link org.eclipse.epsilon.etl.execute.operations.EtlOperationFactory}.
	 */
	@Override
	protected void registerBuiltins(IErlModule module) {
		// As at runtime, the variables are in the global frame, where pre and post blocks
		// declare theirs, so redeclaring one there is reported
		context.getFrameStack().put(
			new Variable("transTrace", new EolNativeType(TransformationTrace.class)),
			new Variable("context", new EolNativeType(IEtlContext.class)),
			new Variable("module", new EolNativeType(EtlModule.class)));

		// Both operations can be called on any object, optionally with the names of the
		// rules whose targets to return. On a collection, equivalent() returns the
		// equivalents of its elements; it is typed Any so that assigning it to a
		// multi-valued feature, as in t.refs = s.refs.equivalent(), is not reported
		// as an assignment of a Sequence to another kind of collection.
		List<EolType> ruleNames = Collections.singletonList(EolPrimitiveType.String);
		builtinOperations.add(new SimpleOperation("equivalent", EolAnyType.Instance, EolAnyType.Instance,
			ruleNames, true, Optional.empty(), Optional.empty()));
		builtinOperations.add(new SimpleOperation("equivalents", EolAnyType.Instance,
			new EolCollectionType("Sequence", EolAnyType.Instance), ruleNames, true, Optional.empty(), Optional.empty()));
	}

	/**
	 * Visits the $lazy annotations of the rules. ETL evaluates them when it chooses its
	 * transformation strategy, in {@code EtlModule.prepareContext()}, before it runs the
	 * pre blocks, so they cannot use the variables that those declare.
	 */
	@Override
	protected void validateBeforePre(IErlModule module) {
		for (TransformationRule rule : ((EtlModule) module).getDeclaredTransformationRules()) {
			if (rule.getAnnotationBlock() != null) {
				for (Annotation annotation : rule.getAnnotationBlock().getAnnotations()) {
					if (isLazyAnnotation(annotation)) {
						annotation.accept(this);
					}
				}
			}
		}
	}

	private static boolean isLazyAnnotation(Annotation annotation) {
		return "lazy".equals(annotation.getName());
	}

	@Override
	protected void validateRules(IErlModule module) {
		for (TransformationRule tr : ((EtlModule) module).getDeclaredTransformationRules()) {
			tr.accept(this);
		}
	}

}
