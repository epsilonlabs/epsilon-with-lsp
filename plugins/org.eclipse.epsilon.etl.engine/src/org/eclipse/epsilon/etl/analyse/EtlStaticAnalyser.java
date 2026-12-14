package org.eclipse.epsilon.etl.analyse;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.eclipse.epsilon.common.module.IModule;
import org.eclipse.epsilon.common.module.ModuleElement;
import org.eclipse.epsilon.common.module.ModuleMarker;
import org.eclipse.epsilon.common.parse.Position;
import org.eclipse.epsilon.common.parse.Region;
import org.eclipse.epsilon.eol.analyse.IModelFactory;
import org.eclipse.epsilon.eol.analyse.IStaticOperation;
import org.eclipse.epsilon.eol.analyse.SimpleOperation;
import org.eclipse.epsilon.eol.dom.Annotation;
import org.eclipse.epsilon.eol.dom.AssignmentStatement;
import org.eclipse.epsilon.eol.dom.Expression;
import org.eclipse.epsilon.eol.dom.NameExpression;
import org.eclipse.epsilon.eol.dom.OperationCallExpression;
import org.eclipse.epsilon.eol.dom.Parameter;
import org.eclipse.epsilon.eol.dom.PropertyCallExpression;
import org.eclipse.epsilon.eol.dom.SimpleAnnotation;
import org.eclipse.epsilon.eol.dom.StatementBlock;
import org.eclipse.epsilon.eol.dom.StringLiteral;
import org.eclipse.epsilon.eol.execute.context.FrameStack;
import org.eclipse.epsilon.eol.execute.context.FrameType;
import org.eclipse.epsilon.eol.execute.context.Variable;
import org.eclipse.epsilon.eol.m3.IMetaClass;
import org.eclipse.epsilon.eol.m3.UnknownMetamodel;
import org.eclipse.epsilon.eol.types.EolAnyType;
import org.eclipse.epsilon.eol.types.EolCollectionType;
import org.eclipse.epsilon.eol.types.EolModelElementType;
import org.eclipse.epsilon.eol.types.EolNativeType;
import org.eclipse.epsilon.eol.types.EolNoType;
import org.eclipse.epsilon.eol.types.EolPrimitiveType;
import org.eclipse.epsilon.eol.types.EolType;
import org.eclipse.epsilon.eol.types.EolUnionType;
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

	/**
	 * The operations of {@link org.eclipse.epsilon.etl.execute.operations.EtlOperationFactory},
	 * equivalent() and equivalents(), which can be called on any object, optionally with the
	 * names of the rules whose targets to return. Their type depends on the rules that can
	 * transform the object: see {@link EtlStaticAnalyser#getEquivalentsType}.
	 */
	private class EquivalentStaticOperation extends SimpleOperation {

		public EquivalentStaticOperation(String name) {
			super(name, EolAnyType.Instance, EolAnyType.Instance, Collections.singletonList(EolPrimitiveType.String),
				true, Optional.empty(), Optional.empty());
		}

		/**
		 * The type of a call that may pass any rule names, e.g. one being completed.
		 */
		@Override
		public EolType getReturnType(EolType contextType, List<EolType> parameterTypes) {
			return getEquivalentsType(this, contextType, null);
		}
	}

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

	/**
	 * Assigning a collection to a multi-valued feature of a model element replaces the elements
	 * of the feature with those of the collection, so in t.refs = s.refs.equivalent() only the
	 * equivalents need to be assignable to the elements of t.refs, whichever kinds of collection
	 * the two are.
	 */
	@Override
	protected void checkAssignment(AssignmentStatement assignmentStatement, EolType targetType, EolType valueType) {
		if (targetType instanceof EolCollectionType && valueType instanceof EolCollectionType
				&& isModelElementProperty(assignmentStatement.getTargetExpression())
				&& isEquivalentCall(assignmentStatement.getValueExpression())) {
			super.checkAssignment(assignmentStatement, ((EolCollectionType) targetType).getContentType(),
				((EolCollectionType) valueType).getContentType());
		}
		else {
			super.checkAssignment(assignmentStatement, targetType, valueType);
		}
	}

	@Override
	protected EolType getReturnType(IStaticOperation operation, OperationCallExpression operationCallExpression,
			EolType contextType, List<EolType> parameterTypes) {
		if (operation instanceof EquivalentStaticOperation) {
			return getEquivalentsType((EquivalentStaticOperation) operation, contextType,
				getRuleNames(operationCallExpression));
		}
		return super.getReturnType(operation, operationCallExpression, contextType, parameterTypes);
	}

	/**
	 * Returns the type of a call of equivalent() or equivalents() on an object of the given type,
	 * from the target parameters of the rules that may transform the object (see
	 * {@link org.eclipse.epsilon.etl.strategy.ITransformationStrategy}): equivalent() returns the
	 * first target of one of them, and equivalents() a Sequence of their targets. On a collection,
	 * equivalents() returns a Sequence of the equivalents() of its elements, and equivalent() the
	 * targets of all its elements, flattened into a Sequence.
	 *
	 * @param ruleNames The names of the rules that the call passes, or null if it passes none
	 *                  or names that are only known at runtime.
	 */
	private EolType getEquivalentsType(EquivalentStaticOperation operation, EolType contextType,
			Set<String> ruleNames) {
		boolean equivalents = "equivalents".equals(operation.getName());
		if (contextType instanceof EolUnionType) {
			List<EolType> types = new ArrayList<>();
			for (EolType type : ((EolUnionType) contextType).containedTypes) {
				types.add(getEquivalentsType(operation, type, ruleNames));
			}
			return EolUnionType.of(types);
		}
		if (contextType instanceof EolCollectionType) {
			EolType elementType = ((EolCollectionType) contextType).getContentType();
			EolCollectionType targets = new EolCollectionType("Sequence", getTargetsType(elementType, ruleNames, false));
			return equivalents ? new EolCollectionType("Sequence", targets) : targets;
		}
		return equivalents ? new EolCollectionType("Sequence", getTargetsType(contextType, ruleNames, false))
			: getTargetsType(contextType, ruleNames, true);
	}

	/**
	 * Returns the type of the targets, or only the first targets, of the rules that may transform
	 * an object of the given type, or Any if no rule is known to transform it.
	 */
	private EolType getTargetsType(EolType sourceType, Set<String> ruleNames, boolean firstOnly) {
		List<EolType> sourceTypes = getMembers(sourceType);
		if (sourceTypes.stream().anyMatch(EtlStaticAnalyser::isUnknown)) {
			return EolAnyType.Instance;
		}
		List<EolType> targetTypes = new ArrayList<>();
		for (TransformationRule rule : ((EtlModule) module).getTransformationRules()) {
			if ((ruleNames == null || ruleNames.contains(rule.getName()))
					&& sourceTypes.stream().anyMatch(type -> mayTransform(rule, type))) {
				for (Parameter targetParameter : rule.getTargetParameters()) {
					EolType targetType = getParameterType(targetParameter);
					targetTypes.add(isUnknown(targetType) ? EolAnyType.Instance : targetType);
					if (firstOnly) {
						break;
					}
				}
			}
		}
		return EolUnionType.of(targetTypes);
	}

	/**
	 * Returns whether a rule may transform an object of the given type, i.e. whether it may
	 * apply to the object (see {@link TransformationRule#appliesTo}): a rule that is not greedy
	 * only applies to objects of its source type, not of its subtypes, and abstract rules
	 * transform nothing. Guards, and $greedy and $abstract annotations, are evaluated at
	 * runtime, so they are assumed to let the rule apply.
	 */
	private boolean mayTransform(TransformationRule rule, EolType type) {
		if (Boolean.TRUE.equals(getBooleanAnnotationValue(rule, "abstract"))) {
			return false;
		}
		EolType sourceType = getParameterType(rule.getSourceParameter());
		if (isUnknown(sourceType)) {
			return true;
		}
		if (Boolean.FALSE.equals(getBooleanAnnotationValue(rule, "greedy"))) {
			return !sourceType.isAbstract() && sourceType.isAssignableTo(type);
		}
		return type.isAssignableTo(sourceType) || sourceType.isAssignableTo(type) || hasCommonSubtype(type, sourceType);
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

		builtinOperations.add(new EquivalentStaticOperation("equivalent"));
		builtinOperations.add(new EquivalentStaticOperation("equivalents"));

		// The operations are typed by the parameters of the rules, including imported ones,
		// and can be called before a rule is visited, e.g. in a pre block or an earlier rule,
		// so the types of the parameters are resolved first. Problems with the types, such as
		// unknown ones, are reported when the rule itself is visited.
		int markerCount = markers.size();
		for (TransformationRule rule : ((EtlModule) module).getTransformationRules()) {
			if (rule.getSourceParameter() != null) {
				visit(rule.getSourceParameter(), false);
			}
			rule.getTargetParameters().forEach(targetParameter -> visit(targetParameter, false));
		}
		markers.subList(markerCount, markers.size()).clear();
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

	/**
	 * Returns the value of a boolean annotation of a rule, as ETL computes it at runtime (see
	 * {@link org.eclipse.epsilon.eol.dom.AnnotatableModuleElement#getBooleanAnnotationValue(String, org.eclipse.epsilon.eol.execute.context.IEolContext)}),
	 * or null if it is computed by an executable annotation.
	 */
	private static Boolean getBooleanAnnotationValue(TransformationRule rule, String name) {
		Annotation annotation = rule.getAnnotation(name);
		if (annotation == null) {
			return false;
		}
		if (!annotation.hasValue()) {
			return true;
		}
		if (annotation instanceof SimpleAnnotation) {
			return Boolean.parseBoolean(((SimpleAnnotation) annotation).getValue());
		}
		return null;
	}

	/**
	 * Returns the names of the rules that a call of equivalent() or equivalents() passes,
	 * or null if it passes none, or some that are only known at runtime.
	 */
	private static Set<String> getRuleNames(OperationCallExpression operationCallExpression) {
		List<Expression> arguments = operationCallExpression.getParameterExpressions();
		if (arguments.isEmpty()) {
			return null;
		}
		Set<String> ruleNames = new HashSet<>();
		for (Expression argument : arguments) {
			if (!(argument instanceof StringLiteral)) {
				return null;
			}
			ruleNames.add(((StringLiteral) argument).getValue());
		}
		return ruleNames;
	}

	/**
	 * Returns whether an expression calls equivalent() or equivalents(), rather than an
	 * operation of the same name declared by the module.
	 */
	private boolean isEquivalentCall(Expression expression) {
		if (!(expression instanceof OperationCallExpression)) {
			return false;
		}
		List<IStaticOperation> operations = getResolvedOperations((OperationCallExpression) expression);
		return !operations.isEmpty() && operations.stream().allMatch(EquivalentStaticOperation.class::isInstance);
	}

	/**
	 * Returns whether an expression is a property of a model element, e.g. t.refs.
	 */
	private boolean isModelElementProperty(Expression expression) {
		return expression instanceof PropertyCallExpression && getResolvedType(
			((PropertyCallExpression) expression).getTargetExpression()) instanceof EolModelElementType;
	}

	private EolType getParameterType(Parameter parameter) {
		return parameter != null && parameter.getTypeExpression() != null
			? getResolvedType(parameter.getTypeExpression()) : EolAnyType.Instance;
	}

	/**
	 * Returns whether nothing is known about the objects of a type, such as which rules may
	 * transform them: for Any, and for the types of models whose metamodel is unknown.
	 */
	private static boolean isUnknown(EolType type) {
		if (type == null || EolAnyType.Instance.equals(type) || EolNoType.Instance.equals(type)) {
			return true;
		}
		if (type instanceof EolModelElementType) {
			IMetaClass metaClass = ((EolModelElementType) type).getMetaClass();
			return metaClass == null || metaClass.getMetamodel() instanceof UnknownMetamodel;
		}
		return false;
	}

	/**
	 * Returns whether a subtype of the first type, e.g. a class with several superclasses,
	 * can be assigned to the second.
	 */
	private static boolean hasCommonSubtype(EolType type, EolType otherType) {
		Deque<EolType> subtypes = new ArrayDeque<>(type.getChildrenTypes());
		Set<EolType> visited = new HashSet<>();
		while (!subtypes.isEmpty()) {
			EolType subtype = subtypes.pop();
			if (visited.add(subtype)) {
				if (subtype.isAssignableTo(otherType)) {
					return true;
				}
				subtypes.addAll(subtype.getChildrenTypes());
			}
		}
		return false;
	}

	/**
	 * Returns the types that make up a type: the members of a union, and the type itself otherwise.
	 */
	private static List<EolType> getMembers(EolType type) {
		if (!(type instanceof EolUnionType)) {
			return Collections.singletonList(type);
		}
		List<EolType> members = new ArrayList<>();
		for (EolType containedType : ((EolUnionType) type).containedTypes) {
			members.addAll(getMembers(containedType));
		}
		return members;
	}

	@Override
	protected void validateRules(IErlModule module) {
		for (TransformationRule tr : ((EtlModule) module).getDeclaredTransformationRules()) {
			tr.accept(this);
		}
	}

}
